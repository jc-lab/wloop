// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Guests that link C code (QuickJS): rust/conformance-js built for wasm32-wasip1 (Host-provided WASI) and for
// wasm32-unknown-unknown (rquickjs' own libc shim, fed by a raw import). spec/ABI.md Appendix E.
// Build first: see README.md ("Guests with C code").
package kr.jclab.wloop

import com.dylibso.chicory.wasi.WasiOptions
import com.dylibso.chicory.wasi.WasiPreview1
import kr.jclab.wloop.chicory.toRawHostFunction
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class WasiTest {
    private fun bytes(target: String): ByteArray {
        val f = File("../../target/$target/release/wloop_conformance_js.wasm")
        if (!f.exists()) fail("${f.absolutePath} not found (build rust/conformance-js first, see README.md)")
        return f.readBytes()
    }

    /** Stands in for wloop_http.fetch where a test does not fetch. */
    private val noHttp = imports { module("wloop_http") { raw("fetch") { _, _ -> throw RuntimeException("no HTTP in this test") } } }

    private fun nowUs(value: Double, type: WasmValType = WasmValType.F64) =
        RawHostFunction("env", "__rquickjs_host_now_us", WasmFuncType(listOf(), listOf(type))) { _, _ ->
            longArrayOf(if (type == WasmValType.F64) value.toRawBits() else value.toLong())
        }

    private val yieldFn = RawHostFunction("wasi_snapshot_preview1", "sched_yield", WasmFuncType(listOf(), listOf(WasmValType.I32))) { _, _ -> longArrayOf(0) }

    private fun load(target: String, configure: WloopConfig.() -> Unit = {}): Pair<Wloop, List<Pair<LogLevel, String>>> {
        val logs = CopyOnWriteArrayList<Pair<LogLevel, String>>()
        val w = Wloop.create(bytes(target)) {
            runtime = RUNTIME
            log = { l, m -> logs += l to m }
            imports = stdImports() + noHttp
            if (target == "wasm32-wasip1") wasi()
            configure()
        }
        return w to logs
    }

    @Test
    fun `wasip1 guest runs scripts with Host-provided WASI`() {
        val (w, logs) = load("wasm32-wasip1")
        w.use {
            assertEquals(1u, w.c("ctor_runs"), "_initialize ran exactly once")
            assertFalse("_initialize" in w.module.exportNames)
            assertEquals("3", w.c("js_eval", "1 + 2"))
            assertEquals("""{"a":[1,"x"],"t":"number"}""", w.c("js_eval", """({a: [1, "x"], t: typeof wloop.now()})"""))
            // Date.now() reads WASI clock_time_get, wloop.now() reads wloop_std.unix_time_ms.
            assertEquals("true", w.c("js_eval", "Math.abs(Date.now() - wloop.now()) < 5000"))
            assertEquals("16", w.c("js_eval", "wloop.randomBytes(16).length"))
            assertEquals("undefined", w.c("js_eval", "undefined"))

            w.c("js_eval", """console.log("hi", 1); console.error("bad"); 0""")
            assertTrue(LogLevel.INFO to "hi 1" in logs, logs.toString())
            assertTrue(LogLevel.WARN to "bad" in logs, logs.toString())

            assertErr(w.err("js_eval", "throw new TypeError('boom')"), Category.GUEST, """Error: boom\n\s+at <eval>""", 1)
            assertEquals(1u, w.c("ctor_runs"), "exports are not wrapped with constructors")
        }
    }

    /** wasi-libc's malloc (QuickJS) grows memory directly while the wloop allocator grows it through page_alloc. */
    @Test
    fun `wasip1 guest shares memory between wasi-libc malloc and the wloop allocator`() {
        load("wasm32-wasip1").first.use { w ->
            repeat(3) {
                assertEquals("100000", w.c("js_eval", "let a = []; for (let i = 0; i < 100000; i++) a.push({i, s: 'v' + i}); a.length"))
                val big = w.c("js_eval", "'xy'.repeat(1 << 20)") as String
                assertEquals((2 shl 20) + 2, big.length)
                assertTrue(big.startsWith("\"xyxy") && big.endsWith("xy\""))
            }
        }
    }

    @Test
    fun `wasip1 guest gets args, environ, random, clocks and stdio`() {
        val (w, logs) = load("wasm32-wasip1")
        w.use {
            assertEquals("", w.c("wasi_args"))
            assertEquals("", w.c("wasi_env"))
            assertEquals("", w.c("wasi_stdin"))
            assertErr(w.err("wasi_read_file", "/etc/hostname"), Category.GUEST, "/etc/hostname: ")
            val r = w.c("wasi_random", 32u) as ByteArray
            assertEquals(32, r.size)
            assertTrue(r.any { it != 0.toByte() })
            val now = w.c("wasi_time_ms") as Long
            assertTrue(abs(System.currentTimeMillis() - now) < 5000, "$now")

            w.c("wasi_print", "one\ntwo\npart", "err\n")
            assertTrue(LogLevel.INFO to "one" in logs && LogLevel.INFO to "two" in logs, logs.toString())
            assertTrue(LogLevel.WARN to "err" in logs, logs.toString())
            assertFalse(LogLevel.INFO to "part" in logs, "a partial line waits for its newline")
        }
        assertTrue(LogLevel.INFO to "part" in logs, "close flushes a partial line")
    }

    @Test
    fun `wasi settings give args, env, stdin and streams`() {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val (w, logs) = load("wasm32-wasip1") {
            wasi {
                args = listOf("app", "-v", "two words")
                env = linkedMapOf("B" to "2", "A" to "1=one")
                stdin = "line 1\nline 2\n".toByteArray()
                stdout = out
                stderr = err
            }
        }
        w.use {
            assertEquals("app\n-v\ntwo words", w.c("wasi_args"))
            assertEquals("B=2\nA=1=one", w.c("wasi_env"))
            assertEquals("line 1\nline 2\n", w.c("wasi_stdin"))
            assertEquals("", w.c("wasi_stdin"), "stdin is read once per instance")
            assertErr(w.err("wasi_read_file", "/data/missing"), Category.GUEST, "/data/missing: ")
            w.c("wasi_print", "out\npartial", "err\n")
            assertEquals("out\npartial", out.toString(Charsets.UTF_8))
            assertEquals("err\n", err.toString(Charsets.UTF_8))
            assertFalse(logs.any { it.second == "out" || it.second == "err" }, "given streams replace the log")
        }
        load("wasm32-wasip1") { wasi { stdin = "again".toByteArray() } }.first.use { assertEquals("again", it.c("wasi_stdin")) }
    }

    @Test
    fun `wasi directories give files where the runtime supports them`() {
        val dir = Files.createTempDirectory("wloop-wasi")
        Files.writeString(dir.resolve("data.txt"), "from the host")
        if (RUNTIME_NAME == "wasmtime") {
            val e = assertFailsWith<WloopException> { load("wasm32-wasip1") { wasi { directories = mapOf("/data" to dir) } } }
            assertErr(e, Category.INVALID_ARGUMENT, "wasi.directories")
            return
        }
        load("wasm32-wasip1") { wasi { directories = mapOf("/data" to dir) } }.first.use { w ->
            assertEquals("from the host", w.c("wasi_read_file", "/data/data.txt"))
            assertErr(w.err("wasi_read_file", "/data/missing"), Category.GUEST, "/data/missing: ")
        }
    }

    /** rawImports can carry a WASI implementation of the application's own, here Chicory's with custom options. */
    @Test
    fun `own WasiPreview1 through rawImports`() {
        assumeTrue(RUNTIME_NAME == "chicory", "Chicory host functions need ChicoryRuntime")
        val own = WasiPreview1.builder().withOptions(WasiOptions.builder().withArguments(listOf("own", "wasi")).build()).build()
        own.use {
            load("wasm32-wasip1") { wasi = null; rawImports = own.toHostFunctions().map { it.toRawHostFunction() } }.first.use { w ->
                assertEquals("own\nwasi", w.c("wasi_args"))
                assertEquals("3", w.c("js_eval", "1 + 2"))
            }
        }
    }

    @Test
    fun `wasi is off unless set`() {
        fun create(configure: WloopConfig.() -> Unit) = assertFailsWith<WloopException> {
            Wloop.create(bytes("wasm32-wasip1")) {
                runtime = RUNTIME
                imports = stdImports() + noHttp
                configure()
            }.close()
        }
        assertErr(create {}, Category.NOT_FOUND, """wasi_snapshot_preview1\.\* \(WASI is off: set wasi\)""")
        assertErr(create { wasi(); rawImports = listOf(yieldFn) }, Category.INVALID_ARGUMENT, "not both")
        assertErr(create { wasi { env = mapOf("A=B" to "c") } }, Category.INVALID_ARGUMENT, """wasi\.env""")
        assertErr(create { wasi { args = listOf("a\u0000b") } }, Category.INVALID_ARGUMENT, """wasi\.args""")
    }

    @Test
    fun `wasip1 guest ends as a trap on proc_exit`() {
        load("wasm32-wasip1").first.use { w ->
            assertErr(w.err("wasi_exit", 3u), Category.TRAP, """proc_exit\(3\)""")
            assertTrue(w.poisonedError != null)
        }
    }

    /** The wasm32-unknown-unknown build has no WASI: rquickjs' shim imports env.__rquickjs_host_now_us() -> f64. */
    @Test
    fun `raw imports feed rquickjs' wasm32-unknown-unknown shim`() {
        load("wasm32-unknown-unknown") { rawImports = listOf(nowUs(1234567890123000.0)) }.first.use { w ->
            assertEquals(1u, w.c("ctor_runs"))
            assertEquals("1234567890123", w.c("js_eval", "Date.now()"))
            assertEquals("[1,2,3]", w.c("js_eval", "[1, 2, 3].map(x => x * wloop.randomBytes(1).length)"))
        }
    }

    /**
     * Deep JS recursion recurses natively in the guest. It must end as an error, QuickJS' own stack check (GUEST) or a
     * wasm stack overflow (TRAP), never take the JVM down.
     */
    @Test
    fun `deep recursion ends as an error`() {
        load("wasm32-unknown-unknown") { rawImports = listOf(nowUs(0.0)) }.first.use { w ->
            val e = w.err("js_eval", "function f(n) { return n == 0 ? 0 : 1 + f(n - 1) } f(1e7)")
            assertTrue(e.category == Category.GUEST || e.category == Category.TRAP, e.toString())
            if (e.category == Category.GUEST) assertEquals("3", w.c("js_eval", "1 + 2"), "the instance stays usable")
        }
        if (RUNTIME_NAME != "wasmtime") return
        // A small wasm stack runs out before QuickJS' check does: a trap that poisons the instance.
        load("wasm32-unknown-unknown") {
            runtime = kr.jclab.wloop.wasmtime.WasmtimeRuntime(maxWasmStack = 64L shl 10)
            rawImports = listOf(nowUs(0.0))
        }.first.use { w ->
            assertErr(w.err("js_eval", "function f(n) { return n == 0 ? 0 : 1 + f(n - 1) } f(1e7)"), Category.TRAP, "call stack exhausted")
            assertNotNull(w.poisonedError)
            assertErr(w.err("js_eval", "1"), Category.TRAP, "poisoned")
        }
    }

    @Test
    fun `raw import errors`() {
        val unknown = bytes("wasm32-unknown-unknown")
        fun create(wasm: ByteArray = unknown, raw: List<RawHostFunction>) = assertFailsWith<WloopException> {
            Wloop.create(wasm) {
                runtime = RUNTIME
                imports = stdImports() + noHttp
                rawImports = raw
            }.close()
        }
        assertErr(create(raw = listOf()), Category.NOT_FOUND, """missing imports: env\.__rquickjs_host_now_us""")
        val other = RawHostFunction("env", "other", WasmFuncType(listOf(), listOf())) { _, _ -> null }
        assertErr(create(raw = listOf(other)), Category.NOT_FOUND, """env\.__rquickjs_host_now_us \(rawImports\)""")
        assertErr(create(raw = listOf(nowUs(0.0, WasmValType.I32))), Category.TRAP, "__rquickjs_host_now_us|type")
        val wloopFn = RawHostFunction("wloop", "log", WasmFuncType(listOf(), listOf())) { _, _ -> null }
        assertErr(create(raw = listOf(wloopFn)), Category.INVALID_ARGUMENT, "\"wloop\"")
        // A module in rawImports replaces the built-in WASI entirely.
        assertErr(
            create(bytes("wasm32-wasip1"), listOf(yieldFn)),
            Category.NOT_FOUND,
            """wasi_snapshot_preview1\.fd_write \(rawImports\)""",
        )
    }
}
