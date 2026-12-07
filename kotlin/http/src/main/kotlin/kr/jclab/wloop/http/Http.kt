// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Kotlin implementation of the Host module `wloop_http` (spec/ABI.md appendix C; see rust/guest/wloop-http).
// A separate artifact (wloop-host-http) so that the core runtime has no HTTP dependency.
package kr.jclab.wloop.http

import kr.jclab.wloop.Category
import kr.jclab.wloop.Imports
import kr.jclab.wloop.WloopException
import kr.jclab.wloop.imports

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.channels.UnresolvedAddressException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException

/** HOST category error codes (same as wloop_http::code). */
object HttpErrorCode {
    const val INVALID_URL = 1
    const val DENIED = 2
    /** Failure after a connection was established: the request may have been sent. */
    const val NETWORK = 3
    const val TOO_LARGE = 4
    /** No connection could be established (DNS, refused, timed out, TLS handshake): the request was not sent. */
    const val CONNECT = 5
    const val TOO_MANY_REDIRECTS = 6
}

private const val MAX_REDIRECTS = 20
private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
/** Request headers dropped when a redirect turns the request into a body-less GET. */
private val BODY_HEADERS = setOf("content-type", "content-length", "content-encoding", "content-language", "content-location")
/** Request headers dropped when a redirect changes origin. */
private val CREDENTIAL_HEADERS = setOf("authorization", "proxy-authorization", "cookie")

/**
 * Whether [e] positively comes from setting up the connection (DNS, TCP connect, TLS handshake), i.e. no byte of the
 * request was written. Anything else is reported as NETWORK.
 */
private fun isConnectFailure(e: Throwable): Boolean {
    var c: Throwable? = e
    while (c != null) {
        if (c is ConnectException || c is HttpConnectTimeoutException || c is SSLHandshakeException ||
            c is UnknownHostException || c is UnresolvedAddressException
        ) return true
        c = c.cause
    }
    return false
}

private fun origin(u: URI): String {
    val port = if (u.port != -1) u.port else if (u.scheme == "https") 443 else 80
    return "${u.scheme}://${u.host.lowercase()}:$port"
}

/** wloop_http settings. */
class HttpOptions {
    /** Allowed host names ("*.example.com" supported). null allows every http/https URL. */
    var allow: List<String>? = null

    /** Per-URL allow check (takes precedence over [allow]). */
    var allowIf: ((URI) -> Boolean)? = null

    /** Response body limit (default 16 MiB). */
    var maxBodyBytes: Long = 16L shl 20

    /** Value used when the Guest gives no timeout. */
    var defaultTimeoutMs: Long = 30_000

    /**
     * HTTP client to use (default: a new client). It must not follow redirects itself ([HttpClient.Redirect.NEVER]):
     * wloop_http follows them so that every hop is checked against [allow] / [allowIf].
     */
    var client: HttpClient? = null

    internal fun allowed(u: URI): Boolean {
        allowIf?.let { return it(u) }
        val list = allow ?: return true
        val host = u.host.lowercase()
        return list.any { a ->
            val p = a.lowercase()
            if (p.startsWith("*.")) host.endsWith(p.substring(1)) else host == p
        }
    }
}

private fun hostError(code: Int, msg: String, cause: Throwable? = null) = WloopException(Category.HOST, code, msg, cause)

/** Collects the body only up to the limit. */
private class LimitedBody(private val limit: Long, declared: Long) : HttpResponse.BodySubscriber<ByteArray> {
    private val result = CompletableFuture<ByteArray>()
    private val out = ByteArrayOutputStream()
    private var subscription: Flow.Subscription? = null
    private val tooLarge = if (declared > limit) "response body ($declared bytes) exceeds $limit bytes" else null

    override fun getBody() = result

    override fun onSubscribe(s: Flow.Subscription) {
        subscription = s
        if (tooLarge != null) {
            s.cancel()
            result.completeExceptionally(hostError(HttpErrorCode.TOO_LARGE, tooLarge))
        } else {
            s.request(Long.MAX_VALUE)
        }
    }

    override fun onNext(items: List<ByteBuffer>) {
        if (result.isDone) return
        for (b in items) {
            if (out.size() + b.remaining() > limit) {
                subscription?.cancel()
                result.completeExceptionally(hostError(HttpErrorCode.TOO_LARGE, "response body exceeds $limit bytes"))
                return
            }
            val arr = ByteArray(b.remaining())
            b.get(arr)
            out.write(arr)
        }
    }

    /** Stops receiving and closes the connection (cancellation/timeout). */
    fun abort(cause: Throwable) {
        subscription?.cancel()
        result.completeExceptionally(cause)
    }

    override fun onError(t: Throwable) {
        result.completeExceptionally(t)
    }

    override fun onComplete() {
        result.complete(out.toByteArray())
    }
}

/** The wloop_http module to put in `imports`. */
fun httpImports(configure: HttpOptions.() -> Unit = {}): Imports {
    val o = HttpOptions().apply(configure)
    val client = o.client ?: HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
    require(client.followRedirects() == HttpClient.Redirect.NEVER) {
        "HttpOptions.client must use HttpClient.Redirect.NEVER: wloop_http follows redirects itself to check every hop"
    }

    /** Parses and checks a URL (the original one, or a redirect target resolved against [base]). */
    fun checkUrl(raw: String, base: URI?): URI {
        val u = try {
            if (base != null) base.resolve(raw) else URI(raw)
        } catch (e: Exception) {
            throw hostError(HttpErrorCode.INVALID_URL, if (base != null) "invalid redirect location: $raw" else "invalid URL: $raw", e)
        }
        if (u.scheme != "http" && u.scheme != "https") throw hostError(HttpErrorCode.INVALID_URL, "unsupported scheme: ${u.scheme}:")
        if (u.host == null) throw hostError(HttpErrorCode.INVALID_URL, "invalid URL: $raw")
        if (!o.allowed(u)) throw hostError(HttpErrorCode.DENIED, "host not allowed: ${u.host}")
        return u
    }

    suspend fun fetch(
        method: String,
        rawUrl: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
        timeoutMs: UInt?,
        redirect: String?,
    ): Any {
        val follow = when (redirect) {
            null, "follow" -> true
            "manual" -> false
            else -> throw WloopException.invalidArgument("unsupported redirect mode: $redirect")
        }
        var u = checkUrl(rawUrl, null)
        var reqMethod = method
        var reqHeaders = headers
        var reqBody = body
        val limitMs = timeoutMs?.toLong() ?: o.defaultTimeoutMs
        // Aborts the exchange in flight. Once response headers have arrived, cancelling the future alone does not
        // stop body reception: the subscription is cancelled too.
        var abort: (Throwable) -> Unit = {}

        try {
            return withTimeout(limitMs) {
                var hops = 0
                while (true) {
                    val req = try {
                        HttpRequest.newBuilder(u)
                            .method(reqMethod, reqBody?.takeIf { it.isNotEmpty() }?.let { HttpRequest.BodyPublishers.ofByteArray(it) } ?: HttpRequest.BodyPublishers.noBody())
                            .apply { for ((k, v) in reqHeaders) header(k, v) }
                            .build()
                    } catch (e: IllegalArgumentException) {
                        throw hostError(HttpErrorCode.INVALID_URL, "invalid request: ${e.message}", e)
                    }
                    val limited = AtomicReference<LimitedBody?>()
                    val future = client.sendAsync(req) { info ->
                        if (follow && info.statusCode() in REDIRECT_STATUSES && info.headers().firstValue("location").isPresent) {
                            HttpResponse.BodySubscribers.replacing(ByteArray(0)) // a redirect: its body is not needed
                        } else {
                            LimitedBody(o.maxBodyBytes, info.headers().firstValueAsLong("content-length").orElse(-1)).also { limited.set(it) }
                        }
                    }
                    abort = { e ->
                        future.cancel(true)
                        limited.get()?.abort(e)
                    }
                    // Await a copy: on cancellation await() calls cancel(false), which would complete `future` without
                    // aborting the exchange and turn the cancel(true) in abort into a no-op.
                    val res = future.copy().await()
                    val location = res.headers().firstValue("location").orElse(null)
                    if (!follow || res.statusCode() !in REDIRECT_STATUSES || location == null) {
                        val hs = res.headers().map().entries
                            .sortedBy { it.key.lowercase() }
                            .flatMap { (k, vs) -> vs.map { k.lowercase() to it } }
                        return@withTimeout listOf(res.statusCode().toUInt(), hs, res.body())
                    }
                    if (hops++ == MAX_REDIRECTS) {
                        throw hostError(HttpErrorCode.TOO_MANY_REDIRECTS, "$method $rawUrl: more than $MAX_REDIRECTS redirects")
                    }
                    val next = checkUrl(location, u)
                    val status = res.statusCode()
                    val upper = reqMethod.uppercase()
                    if ((status == 303 && upper != "HEAD") || ((status == 301 || status == 302) && upper == "POST")) {
                        reqMethod = "GET"
                        reqBody = null
                        reqHeaders = reqHeaders.filter { it.first.lowercase() !in BODY_HEADERS }
                    }
                    if (origin(next) != origin(u)) reqHeaders = reqHeaders.filter { it.first.lowercase() !in CREDENTIAL_HEADERS }
                    u = next
                }
                @Suppress("UNREACHABLE_CODE") // the loop only exits through return@withTimeout or a throw
                Unit
            }
        } catch (e: TimeoutCancellationException) {
            abort(e)
            throw WloopException(Category.TIMEOUT, 0, "$method $u timed out after $limitMs ms", e)
        } catch (e: CancellationException) {
            abort(e) // the Guest cancelled: abort the in-flight request
            throw e
        } catch (e: Throwable) {
            val cause = if (e is CompletionException && e.cause != null) e.cause!! else e
            if (cause is WloopException) throw cause
            val code = if (isConnectFailure(cause)) HttpErrorCode.CONNECT else HttpErrorCode.NETWORK
            throw hostError(code, "$reqMethod $u failed: ${cause.message ?: cause.javaClass.simpleName}", cause)
        }
    }

    return imports {
        module("wloop_http") {
            async("fetch") { method: String, url: String, headers: List<Pair<String, String>>, body: ByteArray?, timeoutMs: UInt?, redirect: String? ->
                fetch(method, url, headers, body, timeoutMs, redirect)
            }
        }
    }
}
