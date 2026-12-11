// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Picks the wasm engine for a module: WloopConfig.runtime, else the `wloop.runtime` system property, else the
// available runtime with the highest priority among those on the classpath.
package kr.jclab.wloop

import kr.jclab.wloop.spi.WasmRuntime
import java.util.ServiceLoader

internal object Runtimes {
    /** System property naming the runtime to use when WloopConfig.runtime is null. */
    const val PROPERTY = "wloop.runtime"

    private val discovered: List<WasmRuntime> by lazy {
        val loaders = listOfNotNull(WasmRuntime::class.java.classLoader, Thread.currentThread().contextClassLoader).distinct()
        loaders.flatMap { cl -> ServiceLoader.load(WasmRuntime::class.java, cl).toList() }.distinctBy { it.javaClass }
    }

    fun select(explicit: WasmRuntime?): WasmRuntime {
        if (explicit != null) return usable(explicit)
        val wanted = System.getProperty(PROPERTY)?.trim()?.takeIf { it.isNotEmpty() }
        if (wanted != null) {
            val r = discovered.firstOrNull { it.name == wanted }
                ?: throw WloopException.notFound("$PROPERTY=$wanted: no such runtime on the classpath (found: ${names()})")
            return usable(r)
        }
        discovered.filter { it.unavailableReason() == null }.maxByOrNull { it.priority }?.let { return it }
        if (discovered.isEmpty()) {
            throw WloopException.notFound("no wloop runtime on the classpath: add kr.jclab:wloop-host-wasmtime or kr.jclab:wloop-host-chicory")
        }
        throw WloopException.notFound("no usable wloop runtime: " + discovered.joinToString("; ") { "${it.name}: ${it.unavailableReason()}" })
    }

    private fun usable(r: WasmRuntime): WasmRuntime {
        r.unavailableReason()?.let { throw WloopException.notFound("wloop runtime ${r.name} is unavailable: $it") }
        return r
    }

    private fun names() = discovered.joinToString { it.name }.ifEmpty { "none" }
}
