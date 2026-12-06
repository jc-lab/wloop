// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop example: fetches the <title> of multiple pages concurrently inside wasm (Rust) (Kotlin host).
//
//   cargo build --release --target wasm32-unknown-unknown -p http-fetch-guest
//   cd examples/http-fetch/kotlin && ../../../kotlin/gradlew run --args="https://example.com https://kotlinlang.org"

import kr.jclab.wloop.LogLevel
import kr.jclab.wloop.Wloop
import kr.jclab.wloop.WloopException
import kr.jclab.wloop.http.httpImports
import kotlinx.coroutines.runBlocking
import java.io.File

fun main(args: Array<String>) = runBlocking {
    val wasm = File("../../../target/wasm32-unknown-unknown/release/http_fetch_guest.wasm").readBytes()
    Wloop.create(wasm) {
        imports = httpImports { defaultTimeoutMs = 10_000 }
        log = { level, msg -> if (level >= LogLevel.INFO) System.err.println("[guest] $msg") }
    }.use { wl ->
        val urls = args.toList().ifEmpty { listOf("https://example.com", "https://www.rust-lang.org", "https://kotlinlang.org") }

        val t0 = System.nanoTime()
        val results = wl.callAs<List<Any?>>("fetch_titles", urls)
        val ms = (System.nanoTime() - t0) / 1_000_000

        for ((url, r) in urls.zip(results)) {
            println(if (r is WloopException) "✗ $url  →  ${r.category}: ${r.message}" else "✓ $url  →  $r")
        }
        println("\n${urls.size} pages fetched concurrently from inside wasm in $ms ms")
        val s = wl.stats()
        println("guest memory: ${s.committedPages} pages committed, ${s.allocatedPages} in use, ${s.growCount} grows")
    }
}
