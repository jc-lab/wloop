// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Simple measurements. WLOOP_BENCH=1 gradle test --tests '*BenchTest*' -i
package kr.jclab.wloop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test

@EnabledIfEnvironmentVariable(named = "WLOOP_BENCH", matches = "1")
class BenchTest {
    private fun bench(label: String, n: Int, f: suspend () -> Unit) = runBlocking {
        repeat(n) { f() } // warm-up (JIT)
        val t0 = System.nanoTime()
        repeat(n) { f() }
        val ns = (System.nanoTime() - t0) / n
        println("BENCH %-28s %10.2f µs/op".format(label, ns / 1000.0))
    }

    @Test
    fun calls() {
        val (w, _) = load(overrides = { async("add_async") { a: Int, b: Int -> a + b } })
        val s16 = "x".repeat(16)
        val data = ByteArray(100_000)
        bench("call add", 20_000) { w.call("add", 1, 2) }
        bench("echo_string 16B", 20_000) { w.call("echo_string", s16) }
        bench("echo_bytes 100KB", 2_000) { w.call("echo_bytes", data) }
        bench("async host add (no wait)", 5_000) { w.call("async_add_via_host", 1, 2) }
        w.close()
    }
}
