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
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Flow

/** HOST category error codes (same as wloop_http::code). */
object HttpErrorCode {
    const val INVALID_URL = 1
    const val DENIED = 2
    const val NETWORK = 3
    const val TOO_LARGE = 4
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

    /** HTTP client to use (default: a new client that follows redirects). */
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
    val client = o.client ?: HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()

    suspend fun fetch(method: String, rawUrl: String, headers: List<Pair<String, String>>, body: ByteArray?, timeoutMs: UInt?): Any {
        val u = try {
            URI(rawUrl)
        } catch (e: Exception) {
            throw hostError(HttpErrorCode.INVALID_URL, "invalid URL: $rawUrl", e)
        }
        if (u.scheme != "http" && u.scheme != "https") throw hostError(HttpErrorCode.INVALID_URL, "unsupported scheme: ${u.scheme}:")
        if (u.host == null) throw hostError(HttpErrorCode.INVALID_URL, "invalid URL: $rawUrl")
        if (!o.allowed(u)) throw hostError(HttpErrorCode.DENIED, "host not allowed: ${u.host}")

        val req = try {
            HttpRequest.newBuilder(u)
                .method(method, if (body != null && body.isNotEmpty()) HttpRequest.BodyPublishers.ofByteArray(body) else HttpRequest.BodyPublishers.noBody())
                .apply { for ((k, v) in headers) header(k, v) }
                .build()
        } catch (e: IllegalArgumentException) {
            throw hostError(HttpErrorCode.INVALID_URL, "invalid request: ${e.message}", e)
        }
        val limitMs = timeoutMs?.toLong() ?: o.defaultTimeoutMs
        val body = java.util.concurrent.atomic.AtomicReference<LimitedBody?>()
        val future = client.sendAsync(req) { info ->
            LimitedBody(o.maxBodyBytes, info.headers().firstValueAsLong("content-length").orElse(-1)).also { body.set(it) }
        }
        // Once response headers have arrived, cancelling the future alone does not stop body reception: cancel the subscription too.
        fun abort(e: Throwable) {
            future.cancel(true)
            body.get()?.abort(e)
        }
        val res = try {
            // Await a copy: on cancellation await() calls cancel(false), which would complete `future` without
            // aborting the exchange and turn the cancel(true) in abort() into a no-op.
            withTimeout(limitMs) { future.copy().await() }
        } catch (e: TimeoutCancellationException) {
            abort(e)
            throw WloopException(Category.TIMEOUT, 0, "$method $u timed out after $limitMs ms", e)
        } catch (e: CancellationException) {
            abort(e) // the Guest cancelled: abort the in-flight request
            throw e
        } catch (e: Throwable) {
            val cause = if (e is CompletionException && e.cause != null) e.cause!! else e
            if (cause is WloopException) throw cause
            throw hostError(HttpErrorCode.NETWORK, "$method $u failed: ${cause.message ?: cause.javaClass.simpleName}", cause)
        }
        val hs = res.headers().map().entries
            .sortedBy { it.key.lowercase() }
            .flatMap { (k, vs) -> vs.map { k.lowercase() to it } }
        return listOf(res.statusCode().toUInt(), hs, res.body())
    }

    return imports {
        module("wloop_http") {
            async("fetch") { method: String, url: String, headers: List<Pair<String, String>>, body: ByteArray?, timeoutMs: UInt? ->
                fetch(method, url, headers, body, timeoutMs)
            }
        }
    }
}
