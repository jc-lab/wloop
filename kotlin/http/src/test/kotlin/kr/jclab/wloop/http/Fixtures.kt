// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Test helpers for the http module.
// Build first: cargo build --release --target wasm32-unknown-unknown -p http-fetch-guest
package kr.jclab.wloop.http

import kr.jclab.wloop.Category
import kr.jclab.wloop.Wloop
import kr.jclab.wloop.WloopException
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

object Wasm {
    fun bytes(name: String): ByteArray {
        val f = File("../../target/wasm32-unknown-unknown/release/$name")
        if (!f.exists()) {
            fail("${f.absolutePath} not found (build the guest first: cargo build --release --target wasm32-unknown-unknown -p http-fetch-guest)")
        }
        return f.readBytes()
    }
}

/** Runtime under test: see host/src/test Fixtures.kt (`wloop.runtime`, WLOOP_INTERPRETER=1). */
val RUNTIME: kr.jclab.wloop.spi.WasmRuntime? =
    if (System.getProperty("wloop.runtime") == "chicory" && System.getenv("WLOOP_INTERPRETER") == "1") kr.jclab.wloop.chicory.ChicoryRuntime(compile = false) else null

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
