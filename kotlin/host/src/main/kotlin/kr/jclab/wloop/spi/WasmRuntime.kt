// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// The contract between the runtime-neutral wloop core (Wloop, WloopModule) and a wasm engine. Applications pick an
// engine by adding its artifact (wloop-host-chicory, wloop-host-wasmtime) or by setting WloopConfig.runtime; they
// do not call these interfaces themselves.
package kr.jclab.wloop.spi

import kr.jclab.wloop.WasiConfig
import kr.jclab.wloop.WasmFuncType
import kr.jclab.wloop.WasmHostFunction
import kr.jclab.wloop.WasmMemory
import java.io.OutputStream

/**
 * A wasm engine. Implementations are found with [java.util.ServiceLoader] (`META-INF/services/kr.jclab.wloop.spi.WasmRuntime`,
 * so they need a no-argument constructor) or passed in [kr.jclab.wloop.WloopConfig.runtime]. Thread-safe.
 */
interface WasmRuntime {
    /** Short name, matched by the `wloop.runtime` system property (e.g. "chicory", "wasmtime"). */
    val name: String

    /** Order when several runtimes are found: the highest available one wins. */
    val priority: Int get() = 0

    /** Why this runtime cannot run here (e.g. no native library for this platform), or null if it can. */
    fun unavailableReason(): String? = null

    /** The `wasi_snapshot_preview1` functions this runtime supplies when WASI is on. */
    val wasiFunctions: Set<String>

    /**
     * Rejects WASI settings this runtime cannot honour (throw [kr.jclab.wloop.WloopException] INVALID_ARGUMENT).
     * Called at module creation when WASI is on.
     */
    fun checkWasi(config: WasiConfig) {}

    /** Stack size for each instance's loop thread, which runs all guest code; 0 for the JVM default. */
    val loopThreadStackSize: Long get() = 0

    /** Parses, validates and compiles a module. Any exception means the bytes are not a usable module. */
    fun compile(wasm: ByteArray): WasmModuleHandle
}

/** An import the module declares. [type] is null for anything but a function. */
class WasmImport(val module: String, val name: String, val type: WasmFuncType?)

enum class WasmExternKind { FUNCTION, MEMORY, TABLE, GLOBAL, OTHER }

/** An export the module declares. [type] is null for anything but a function. */
class WasmExport(val name: String, val kind: WasmExternKind, val type: WasmFuncType?)

/** WASI settings for one instance: the config and the streams fd 1/2 go to when it names none. */
class WasiSetup(val config: WasiConfig, val stdout: OutputStream, val stderr: OutputStream)

/** A compiled module. Thread-safe; [close] releases it once no instance needs it (instances keep what they use). */
interface WasmModuleHandle : AutoCloseable {
    val imports: List<WasmImport>
    val exports: List<WasmExport>

    /**
     * Creates an instance. [imports] is aligned with [imports]: one function per import, or null for a
     * `wasi_snapshot_preview1` import the runtime supplies itself from [wasi] (only when [wasi] is set). Runs the
     * module's start function, if any, but no export.
     *
     * Called on the instance's loop thread; the instance is used only from that thread, then closed.
     */
    fun instantiate(imports: List<WasmHostFunction?>, wasi: WasiSetup?): WasmInstanceHandle

    override fun close() {}
}

/** A live instance. Single-threaded. */
interface WasmInstanceHandle : AutoCloseable {
    /** The exported "memory". */
    val memory: WasmMemory

    /** An exported function, or null. */
    fun function(name: String): WasmFunction?
}

/**
 * An exported function. Arguments and results are encoded as in [WasmHostFunction].
 *
 * A trap throws. An exception thrown by a host function the guest called propagates as it is (or as the cause of
 * what is thrown), and so does [ProcExitException] when the guest calls WASI `proc_exit`.
 */
fun interface WasmFunction {
    /** Returns the first result, or 0 when there is none. */
    fun call(vararg args: Long): Long
}

/** The guest called WASI `proc_exit`. The instance ends as a trap. */
class ProcExitException(val exitCode: Int, cause: Throwable? = null) : RuntimeException("guest called proc_exit($exitCode)", cause)
