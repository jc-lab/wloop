// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Runs examples/http-fetch/guest against a local HTTP server (same content as js/http/test/http.test.ts).
package kr.jclab.wloop.http

import kr.jclab.wloop.Category
import kr.jclab.wloop.Pending
import kr.jclab.wloop.Wloop
import kr.jclab.wloop.WloopConfig
import kr.jclab.wloop.WloopModule

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HttpTest {
    private lateinit var server: HttpServer
    private lateinit var base: String
    /** The same server under another origin (host name differs). */
    private lateinit var otherOrigin: String
    private val slowAborted = AtomicInteger()
    private val inFlight = AtomicInteger()
    private val maxInFlight = AtomicInteger()

    private fun HttpExchange.reply(status: Int, body: ByteArray, type: String? = null) {
        type?.let { responseHeaders.add("content-type", it) }
        sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        responseBody.use { it.write(body) }
    }

    private fun HttpExchange.query(key: String): String? =
        requestURI.rawQuery?.split("&")?.map { it.split("=", limit = 2) }?.firstOrNull { it[0] == key }?.getOrNull(1)
            ?.let { java.net.URLDecoder.decode(it, Charsets.UTF_8) }

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/page") { ex ->
            val name = ex.query("name") ?: "page"
            val n = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(n, ::maxOf)
            Thread.sleep((ex.query("delay") ?: "0").toLong())
            inFlight.decrementAndGet()
            ex.reply(200, "<html><head><title> $name </title></head><body>hi</body></html>".toByteArray(), "text/html")
        }
        server.createContext("/notitle") { it.reply(200, "<p>no title</p>".toByteArray()) }
        server.createContext("/missing") { it.reply(404, "not found".toByteArray()) }
        server.createContext("/slow") { ex ->
            // writes fail when the client disconnects
            try {
                ex.sendResponseHeaders(200, 0)
                repeat(100) {
                    Thread.sleep(50)
                    ex.responseBody.write(" ".toByteArray())
                    ex.responseBody.flush()
                }
                ex.responseBody.write("<title>slow</title>".toByteArray())
                ex.close()
            } catch (_: Exception) {
                slowAborted.incrementAndGet()
            }
        }
        server.createContext("/big") { ex -> ex.reply(200, ByteArray(ex.query("n")!!.toInt()) { 'a'.code.toByte() }) }
        server.createContext("/echo") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            ex.reply(200, "${ex.requestMethod} ${ex.requestHeaders.getFirst("content-type")} $body".toByteArray())
        }
        server.createContext("/redirect") { ex ->
            ex.responseHeaders.add("location", ex.query("to")!!)
            ex.reply(ex.query("status")!!.toInt(), "redirecting".toByteArray())
        }
        server.createContext("/loop") { ex ->
            ex.responseHeaders.add("location", "/loop")
            ex.reply(302, ByteArray(0))
        }
        server.createContext("/inspect") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            fun h(n: String) = ex.requestHeaders.getFirst(n) ?: "-"
            ex.reply(200, "${ex.requestMethod} auth=${h("authorization")} cookie=${h("cookie")} type=${h("content-type")} body=$body".toByteArray())
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
        otherOrigin = "http://localhost:${server.address.port}"
    }

    @AfterTest
    fun stop() = server.stop(0)

    private fun load(configure: HttpOptions.() -> Unit = {}): Wloop =
        WloopModule(Wasm.bytes("http_fetch_guest.wasm"), WloopConfig().apply {
            compile = COMPILE
            imports = httpImports(configure)
            log = { _, _ -> }
        }).instantiate()

    @Test
    fun `fetches a page and extracts the title`() {
        assertEquals("Hello wloop", load().c("fetch_title", "$base/page?name=Hello%20wloop"))
    }

    // The builder form used in README.md, kotlin/README.md and docs/ARCHITECTURE.md: inside `Wloop.create { }`
    // the member `imports { }` shadows the top-level builder, so it must return Imports.
    @Test
    fun `documented imports builder form compiles and works`() {
        val w = Wloop.create(Wasm.bytes("http_fetch_guest.wasm")) {
            compile = COMPILE
            log = { _, _ -> }
            imports = imports {
                module("app") {
                    function("greet") { name: String -> "hello, $name" }
                }
            } + httpImports { allow = listOf("127.0.0.1") }
        }
        w.use { assertEquals("Hello wloop", it.c("fetch_title", "$base/page?name=Hello%20wloop")) }
    }

    @Test
    fun `fetches many pages concurrently, keeping order`() {
        val w = load()
        maxInFlight.set(0)
        val urls = List(20) { "$base/page?name=p$it&delay=50" }
        val t0 = System.nanoTime()
        assertEquals(List(20) { "p$it" }, w.c("fetch_titles", urls))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(maxInFlight.get() > 1, "requests should overlap (max in flight ${maxInFlight.get()})")
        assertTrue(ms < 20 * 50, "took ${ms}ms")
    }

    @Test
    fun `returns per-item errors in a batch`() {
        val r = load().c("fetch_titles", listOf("$base/page?name=ok", "$base/missing", "$base/notitle", "nope://x")) as List<*>
        assertEquals("ok", r[0])
        assertErr(r[1] as? Throwable, Category.GUEST, "HTTP 404", 404)
        assertErr(r[2] as? Throwable, Category.GUEST, "no <title>")
        assertErr(r[3] as? Throwable, Category.HOST, code = HttpErrorCode.INVALID_URL)
    }

    @Test
    fun `POST with body and headers`() {
        assertEquals("200 POST text/plain 안녕 wloop", load().c("post_echo", "$base/echo", "안녕 wloop"))
    }

    @Test
    fun `guest timeout aborts the in-flight HTTP request`() {
        val w = load()
        slowAborted.set(0)
        assertErr(w.err("fetch_title_within", "$base/slow", 100u), Category.TIMEOUT, "timed out after 100 ms")
        eventually("server sees the connection closed") { slowAborted.get() == 1 }
        assertEquals(Pending(0, 0), w.pending())
    }

    @Test
    fun `host-side cancellation via coroutine timeout`() = runBlocking {
        val w = load()
        slowAborted.set(0)
        assertFailsWith<TimeoutCancellationException> { withTimeout(100) { w.call("fetch_title", "$base/slow") } }
        withContext(Dispatchers.IO) { eventually("server sees the connection closed") { slowAborted.get() == 1 } }
    }

    @Test
    fun `enforces the host allowlist`() {
        assertErr(load { allow = listOf("example.com") }.err("fetch_title", "$base/page"), Category.HOST, "not allowed: 127\\.0\\.0\\.1", HttpErrorCode.DENIED)
        assertEquals("ok", load { allowIf = { it.host == "127.0.0.1" } }.c("fetch_title", "$base/page?name=ok"))
    }

    @Test
    fun `enforces the body size limit`() {
        assertErr(load { maxBodyBytes = 1000 }.err("fetch_title", "$base/big?n=5000"), Category.HOST, code = HttpErrorCode.TOO_LARGE)
    }

    @Test
    fun `reports a refused connection as CONNECT (request not sent)`() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort } // bound, then released
        assertErr(load().err("fetch_title", "http://127.0.0.1:$port/"), Category.HOST, code = HttpErrorCode.CONNECT)
    }

    @Test
    fun `reports a connection dropped after the request as NETWORK`() {
        // A raw server that reads each request and closes the connection without a response. It keeps accepting
        // because the JDK client retries an idempotent request once on a new connection.
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { ss ->
            val t = Thread {
                while (!ss.isClosed) runCatching {
                    ss.accept().use { sock ->
                        val input = sock.getInputStream()
                        var last = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            last = (last shl 8) or b
                            if (last == 0x0D0A0D0A) break // end of the request head
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            assertErr(load().err("fetch_title", "http://127.0.0.1:${ss.localPort}/"), Category.HOST, code = HttpErrorCode.NETWORK)
        }
    }

    private fun Wloop.request(method: String, url: String, headers: List<Pair<String, String>> = emptyList(), body: String? = null, manual: Boolean = false) =
        c("request", method, url, headers, body, manual)

    private fun to(status: Int, target: String) = "$base/redirect?status=$status&to=${URLEncoder.encode(target, Charsets.UTF_8)}"

    @Test
    fun `redirects - follows, keeping credentials on the same origin`() {
        assertEquals(listOf(200u, "", "GET auth=a cookie=- type=- body="), load().request("GET", to(302, "/inspect"), listOf("authorization" to "a")))
    }

    @Test
    fun `redirects - 303 turns a POST into a body-less GET`() {
        val r = load().request("POST", to(303, "/inspect"), listOf("content-type" to "text/plain"), "hi")
        assertEquals(listOf(200u, "", "GET auth=- cookie=- type=- body="), r)
    }

    @Test
    fun `redirects - 307 keeps the method and body`() {
        val r = load().request("POST", to(307, "/inspect"), listOf("content-type" to "text/plain"), "hi")
        assertEquals(listOf(200u, "", "POST auth=- cookie=- type=text/plain body=hi"), r)
    }

    @Test
    fun `redirects - drops credentials when the origin changes`() {
        val r = load().request("GET", to(302, "$otherOrigin/inspect"), listOf("authorization" to "a", "cookie" to "c=1"))
        assertEquals(listOf(200u, "", "GET auth=- cookie=- type=- body="), r)
    }

    @Test
    fun `redirects - manual mode returns the 3xx response as is`() {
        assertEquals(listOf(302u, "/inspect", "redirecting"), load().request("GET", to(302, "/inspect"), manual = true))
    }

    @Test
    fun `redirects - every target is checked against the allowlist`() {
        val w = load { allow = listOf("127.0.0.1") }
        val e = w.err("request", "GET", to(302, "$otherOrigin/inspect"), emptyList<Pair<String, String>>(), null, false)
        assertErr(e, Category.HOST, "not allowed: localhost", HttpErrorCode.DENIED)
    }

    @Test
    fun `redirects - stops after 20`() {
        val e = load().err("request", "GET", "$base/loop", emptyList<Pair<String, String>>(), null, false)
        assertErr(e, Category.HOST, code = HttpErrorCode.TOO_MANY_REDIRECTS)
    }

    @Test
    fun `rejects a custom client that follows redirects itself`() {
        assertFailsWith<IllegalArgumentException> {
            httpImports { client = java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NORMAL).build() }
        }
    }

    @Test
    fun `large responses flow into guest memory`() {
        val w = load()
        assertErr(w.err("fetch_title", "$base/big?n=3000000"), Category.GUEST, "no <title>", 404)
        assertEquals(Pending(0, 0), w.pending())
    }

    /** One wasm32-wasip1 guest that uses WASI (QuickJS on wasi-libc), wloop_std and wloop_http together (spec Appendix E). */
    @Test
    fun `wasip1 guest fetches with wloop_http and evaluates the body with QuickJS`() {
        val f = java.io.File("../../target/wasm32-wasip1/release/wloop_conformance_js.wasm")
        if (!f.exists()) kotlin.test.fail("${f.absolutePath} not found (build rust/conformance-js first, see README.md)")
        Wloop.create(f.readBytes()) {
            compile = COMPILE
            imports = kr.jclab.wloop.stdImports() + httpImports()
            wasi()
        }.use { w ->
            val script = """body.match(/<title>\s*(.*?)\s*<\/title>/)[1] + ":" + wloop.randomBytes(4).length + ":" + (Date.now() > 0)"""
            assertEquals("\"Hello:4:true\"", w.c("js_eval_fetch", "$base/page?name=Hello", script))
            assertErr(w.err("js_eval_fetch", "$base/missing", "body"), Category.GUEST, "HTTP 404")
        }
    }
}
