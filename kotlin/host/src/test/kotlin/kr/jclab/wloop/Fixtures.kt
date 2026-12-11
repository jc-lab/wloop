// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Shared test helpers: conformance guest paths and the `app` module import (see rust/conformance/src/lib.rs).
// Build first: cargo build --release --target wasm32-unknown-unknown -p wloop-conformance
package kr.jclab.wloop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

object Wasm {
    private val cache = ConcurrentHashMap<String, WloopModule>()

    fun bytes(name: String): ByteArray {
        val f = File("../../target/wasm32-unknown-unknown/release/$name")
        if (!f.exists()) {
            fail("${f.absolutePath} not found (build the guests first: cargo build --release --target wasm32-unknown-unknown -p wloop-conformance)")
        }
        return f.readBytes()
    }

    /** Modules with the same settings are compiled only once. */
    fun module(key: String, name: String, config: () -> WloopConfig): WloopModule =
        cache.getOrPut(key) { WloopModule(bytes(name), config()) }
}

class Probe {
    val slowCalls = AtomicInteger()
    val slowAborted = AtomicInteger()
    val logs = CopyOnWriteArrayList<Pair<LogLevel, String>>()

    fun takeLogs(): List<Pair<LogLevel, String>> = logs.toList().also { logs.clear() }
}

/** The `app` module (and the optional `wloop_std` module) required by the conformance guest. */
fun appImports(p: Probe, overrides: ModuleImports.() -> Unit = {}) = stdImports() + imports {
    module("app") {
        function("greet") { name: String -> "hello, $name" }
        function("add") { a: Int, b: Int -> a + b }
        function("fail") { msg: String -> throw RuntimeException(msg) }
        function("fail_detail") { json: String ->
            throw WloopException(Category.HOST, 9, "with detail", detail = WStruct(Codec.JSON, json.toByteArray()))
        }
        raw("echo") { _, args -> args[0] }
        async("add_async") { a: Int, b: Int ->
            delay(1)
            a + b
        }
        async("fail_async") { msg: String ->
            delay(1)
            throw RuntimeException(msg)
        }
        async("slow") { ms: UInt ->
            p.slowCalls.incrementAndGet()
            try {
                delay(ms.toLong())
                ms
            } catch (e: CancellationException) {
                p.slowAborted.incrementAndGet()
                throw e
            }
        }
        async("never") { awaitCancellation() }
        overrides()
    }
}

/** A new instance per test. The probe cannot be swapped per instance, so the module is compiled separately. */
fun load(
    maxPages: Int = 16384,
    pollBudget: Int = 64,
    detectDeadlock: Boolean = true,
    overrides: ModuleImports.() -> Unit = {},
): Pair<Wloop, Probe> {
    val p = Probe()
    val w = WloopModule(Wasm.bytes("wloop_conformance.wasm"), WloopConfig().apply {
        this.maxPages = maxPages
        this.pollBudget = pollBudget
        this.detectDeadlock = detectDeadlock
        runtime = RUNTIME
        log = { l, m -> p.logs += l to m }
        imports = appImports(p, overrides)
    }).instantiate()
    return w to p
}

/**
 * The runtime under test is named by the `wloop.runtime` system property, which each Gradle test task sets (`test`:
 * chicory, `testWasmtime`: wasmtime). With WLOOP_INTERPRETER=1, Chicory runs its interpreter.
 */
val RUNTIME_NAME: String = System.getProperty("wloop.runtime") ?: "auto"
val RUNTIME: kr.jclab.wloop.spi.WasmRuntime? =
    if (RUNTIME_NAME == "chicory" && System.getenv("WLOOP_INTERPRETER") == "1") kr.jclab.wloop.chicory.ChicoryRuntime(compile = false) else null

fun Wloop.c(name: String, vararg args: Any?): Any? = callBlocking(name, *args)

fun Wloop.err(name: String, vararg args: Any?): WloopException {
    val v = try {
        callBlocking(name, *args)
    } catch (e: WloopException) {
        return e
    }
    fail("$name: expected an error, got $v")
}

fun assertErr(e: Throwable?, category: Category, pattern: String? = null, code: Int? = null) {
    if (e !is WloopException) fail("expected WloopException, got $e")
    assertEquals(category, e.category, e.message)
    if (pattern != null) assertTrue(Regex(pattern).containsMatchIn(e.message ?: ""), "message \"${e.message}\" does not match /$pattern/")
    if (code != null) assertEquals(code, e.code, e.message)
}

fun eventually(what: String, cond: () -> Boolean) {
    val deadline = System.nanoTime() + 2_000_000_000L
    while (!cond()) {
        if (System.nanoTime() > deadline) fail("timed out waiting for $what")
        Thread.sleep(2)
    }
}
