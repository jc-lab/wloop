// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// JavaScript load on QuickJS in wasm (rust/conformance-js, wasm32-unknown-unknown), per engine. Workloads are in
// src/test/resources/js-bench.txt.
//   WLOOP_BENCH=1 ./gradlew :wloop-host:test :wloop-host:testWasmtime --tests '*JsBenchTest*' -i
// WLOOP_BENCH_WASM=<path> also times compiling and instantiating that guest (e.g. an application's QuickJS core);
// it may import wloop_std, wloop_http (stubbed) and env.__rquickjs_host_now_us.
package kr.jclab.wloop

import kr.jclab.wloop.chicory.ChicoryRuntime
import kr.jclab.wloop.spi.WasmRuntime
import kr.jclab.wloop.wasmtime.WasmtimeRuntime
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

@EnabledIfEnvironmentVariable(named = "WLOOP_BENCH", matches = "1")
class JsBenchTest {
    private val workloads: List<Pair<String, String>> = run {
        val text = javaClass.getResource("/js-bench.txt")!!.readText()
        text.split(Regex("^### ", RegexOption.MULTILINE)).drop(1).map { s ->
            val nl = s.indexOf('\n')
            s.substring(0, nl).trim() to s.substring(nl + 1).trim()
        }
    }

    private val nowUs = RawHostFunction("env", "__rquickjs_host_now_us", WasmFuncType(listOf(), listOf(WasmValType.F64))) { _, _ ->
        longArrayOf((System.currentTimeMillis() * 1000.0).toRawBits())
    }

    private fun config(rt: WasmRuntime) = WloopConfig().apply {
        runtime = rt
        log = { _, _ -> }
        imports = stdImports() + imports { module("wloop_http") { raw("fetch") { _, _ -> throw RuntimeException("no HTTP in this benchmark") } } }
        rawImports = listOf(nowUs)
    }

    private fun runtimes(): List<Pair<String, WasmRuntime>> = when (RUNTIME_NAME) {
        "wasmtime" -> listOf("wasmtime" to WasmtimeRuntime(), "wasmtime+signals" to WasmtimeRuntime(signalsBasedTraps = true))
        else -> listOf("chicory" to (RUNTIME ?: ChicoryRuntime()))
    }

    private inline fun ms(f: () -> Unit): Double {
        val t = System.nanoTime()
        f()
        return (System.nanoTime() - t) / 1e6
    }

    @Test
    fun quickjs() {
        val wasm = File("../../target/wasm32-unknown-unknown/release/wloop_conformance_js.wasm").readBytes()
        val runs = if (RUNTIME_NAME == "wasmtime") 7 else 3
        for ((label, rt) in runtimes()) {
            lateinit var m: WloopModule
            val compile = ms { m = WloopModule(wasm, config(rt)) }
            lateinit var w: Wloop
            val inst = ms { w = m.instantiate() }
            println("BENCH %-18s %-14s %10.1f ms   instantiate %8.1f ms".format(label, "compile", compile, inst))
            w.use {
                for ((name, src) in workloads) {
                    var out: Any? = null
                    val t = List(runs) { ms { out = w.callBlocking("js_eval", src) } }
                    if (name == "sha256-256KB") assertEquals(64 + 2, (out as String).length, "$out")
                    val rest = t.drop(1).sorted()
                    println("BENCH %-18s %-14s first %10.1f ms   median %10.1f ms   min %10.1f ms".format(label, name, t[0], rest[rest.size / 2], rest[0]))
                }
            }
            m.close()
        }
    }

    @Test
    fun guestStartup() {
        val path = System.getenv("WLOOP_BENCH_WASM") ?: return
        val wasm = File(path).readBytes()
        for ((label, rt) in runtimes()) {
            repeat(3) {
                lateinit var m: WloopModule
                val compile = ms { m = WloopModule(wasm, config(rt)) }
                val first = ms { m.instantiate().close() }
                val again = ms { m.instantiate().close() }
                println("BENCH %-18s %s: compile %.1f ms, instantiate %.1f ms, again %.1f ms".format(label, File(path).name, compile, first, again))
                m.close()
            }
        }
    }
}
