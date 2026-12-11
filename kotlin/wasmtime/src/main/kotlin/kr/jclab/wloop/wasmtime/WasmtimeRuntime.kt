// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop-host on Wasmtime: wasm compiled to native code by Cranelift, reached through JNI.
package kr.jclab.wloop.wasmtime

import kr.jclab.wloop.WasiConfig
import kr.jclab.wloop.WasmFuncType
import kr.jclab.wloop.WasmHostFunction
import kr.jclab.wloop.WasmMemory
import kr.jclab.wloop.WasmValType
import kr.jclab.wloop.WloopException
import kr.jclab.wloop.spi.WasiSetup
import kr.jclab.wloop.spi.WasmExport
import kr.jclab.wloop.spi.WasmExternKind
import kr.jclab.wloop.spi.WasmFunction
import kr.jclab.wloop.spi.WasmImport
import kr.jclab.wloop.spi.WasmInstanceHandle
import kr.jclab.wloop.spi.WasmModuleHandle
import kr.jclab.wloop.spi.WasmRuntime
import java.lang.ref.Cleaner
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs guests on [Wasmtime](https://wasmtime.dev): wasm is compiled to native code, so large guests (e.g. a
 * JavaScript engine) run at native speed instead of in the JVM.
 *
 * Found automatically when it is on the classpath and its native library supports the platform (priority 100), or
 * set `WloopConfig.runtime = WasmtimeRuntime(...)` for other settings. Bundled platforms: Linux (glibc), macOS and
 * Windows, each on x86_64 and aarch64.
 */
class WasmtimeRuntime(
    /**
     * Let Wasmtime catch out-of-bounds accesses with signal handlers (SIGSEGV etc.) and guard pages instead of explicit
     * bounds checks. Faster, but it installs process-wide signal handlers that must chain correctly with the JVM's.
     * Off by default: generated code then checks bounds itself and never relies on signals.
     */
    val signalsBasedTraps: Boolean = false,
    /** Most native stack the guest may use; deeper recursion traps ("call stack exhausted"). */
    val maxWasmStack: Long = 4L shl 20,
    /** Optimize generated code (Cranelift `speed`). false compiles faster but runs slower. */
    val optimize: Boolean = true,
) : WasmRuntime {
    init {
        require(maxWasmStack in (64L shl 10)..(1L shl 30)) { "maxWasmStack must be between 64 KiB and 1 GiB" }
    }

    override val name: String get() = NAME
    override val priority: Int get() = 100
    override val wasiFunctions: Set<String> get() = Wasi.FUNCTIONS

    /** Room for the JVM frames of host functions on top of the wasm stack. */
    override val loopThreadStackSize: Long get() = maxWasmStack + (4L shl 20)

    override fun unavailableReason(): String? = NativeLibrary.failure

    override fun checkWasi(config: WasiConfig) {
        if (config.directories.isNotEmpty()) {
            throw WloopException.invalidArgument(
                "wasi.directories is not supported by wloop-host-wasmtime: use wloop-host-chicory, or supply $WASI_MODULE in rawImports",
            )
        }
    }

    override fun compile(wasm: ByteArray): WasmModuleHandle {
        NativeLibrary.failure?.let { throw WloopException.notFound("wloop-host-wasmtime is unavailable: $it") }
        return WasmtimeModule(engine(), wasm)
    }

    private fun engine(): Long = engines.computeIfAbsent(EngineKey(signalsBasedTraps, maxWasmStack, optimize)) {
        Native.engineNew(it.signals, it.maxWasmStack, it.optimize)
    }

    override fun toString(): String = "WasmtimeRuntime(signalsBasedTraps=$signalsBasedTraps, maxWasmStack=$maxWasmStack, optimize=$optimize)"

    companion object {
        const val NAME = "wasmtime"
        internal const val WASI_MODULE = "wasi_snapshot_preview1"

        /** Engines live as long as the JVM; one per distinct setting. */
        private val engines = ConcurrentHashMap<EngineKey, Long>()
        internal val cleaner: Cleaner = Cleaner.create()
    }

    private data class EngineKey(val signals: Boolean, val maxWasmStack: Long, val optimize: Boolean)
}

private fun valType(c: Char): WasmValType? = when (c) {
    'i' -> WasmValType.I32
    'I' -> WasmValType.I64
    'f' -> WasmValType.F32
    'F' -> WasmValType.F64
    else -> null
}

/** Parses `kind \0 params \0 results` (see moduleImports in lib.rs). */
private fun funcType(kind: String, params: String, results: String): WasmFuncType? {
    if (kind != "func") return null
    return WasmFuncType(params.map { valType(it) ?: return null }, results.map { valType(it) ?: return null })
}

/** The native module handle, freed by [close] or, failing that, once unreachable. */
private class ModuleState(var handle: Long) : Runnable {
    @Synchronized
    override fun run() {
        if (handle != 0L) Native.moduleFree(handle)
        handle = 0
    }
}

private class WasmtimeModule(private val engine: Long, wasm: ByteArray) : WasmModuleHandle {
    private val state = ModuleState(Native.moduleNew(engine, wasm))
    private val cleanable = WasmtimeRuntime.cleaner.register(this, state)

    override val imports: List<WasmImport>
    override val exports: List<WasmExport>

    init {
        imports = Native.moduleImports(state.handle).map {
            val (m, n, k, p, r) = it.split('\u0000')
            WasmImport(m, n, funcType(k, p, r))
        }
        exports = Native.moduleExports(state.handle).map {
            val (n, k, p, r) = it.split('\u0000')
            val kind = when (k) {
                "func" -> WasmExternKind.FUNCTION
                "memory" -> WasmExternKind.MEMORY
                "table" -> WasmExternKind.TABLE
                "global" -> WasmExternKind.GLOBAL
                else -> WasmExternKind.OTHER
            }
            WasmExport(n, kind, funcType(k, p, r))
        }
    }

    override fun instantiate(imports: List<WasmHostFunction?>, wasi: WasiSetup?): WasmInstanceHandle {
        val fns = imports.toMutableList()
        val w = wasi?.let { Wasi(it) }
        for ((k, imp) in this.imports.withIndex()) {
            if (fns[k] == null) fns[k] = w?.function(imp.name) ?: throw IllegalStateException("no function for ${imp.module}.${imp.name}")
        }
        val dispatcher = Dispatcher(fns.map { it!! }, this.imports.map { val t = it.type!!; t.params.size to t.results.size })
        val handle = synchronized(state) {
            check(state.handle != 0L) { "module is closed" }
            Native.instanceNew(engine, state.handle, dispatcher)
        }
        if (handle == 0L) {
            // A host function failed during the start function.
            throw dispatcher.takeFailure() ?: WasmtimeException("instantiation failed")
        }
        return WasmtimeInstance(handle, dispatcher, exports)
    }

    override fun close() = cleanable.clean()
}

/** Receives every import call from native code (see host_call in lib.rs). */
internal class Dispatcher(private val fns: List<WasmHostFunction>, private val arity: List<Pair<Int, Int>>) {
    lateinit var slots: ByteBuffer
    lateinit var memory: WasmMemory
    private var failure: Throwable? = null

    fun takeFailure(): Throwable? = failure.also { failure = null }

    /** Called from native code. 0: results are in the slots; 1: failed (the exception is kept for the caller). */
    @Suppress("unused")
    fun invoke(index: Int): Int {
        try {
            if (!::slots.isInitialized) throw IllegalStateException("host function called during instantiation")
            val (np, nr) = arity[index]
            val args = LongArray(np) { slots.getLong(SLOT0 + it * 8) }
            val r = fns[index].call(memory, args)
            if (nr > 0) {
                if (r == null || r.size < nr) throw IllegalStateException("host function returned ${r?.size ?: 0} value(s), expected $nr")
                for (k in 0 until nr) slots.putLong(SLOT0 + k * 8, r[k])
            }
            return 0
        } catch (e: Throwable) {
            if (failure == null) failure = e
            return 1
        }
    }

    companion object {
        /** slots[0..1] are the memory header (size, base); values start at slots[2]. */
        const val SLOT0 = 16
    }
}

private class WasmtimeInstance(
    private val handle: Long,
    private val dispatcher: Dispatcher,
    exports: List<WasmExport>,
) : WasmInstanceHandle {
    private val slots: ByteBuffer = Native.slots(handle).order(ByteOrder.nativeOrder())
    private val mem = WasmtimeMemory(handle, slots)
    private val functions = HashMap<String, WasmFunction>()
    private var closed = false

    init {
        dispatcher.slots = slots
        dispatcher.memory = mem
        for ((idx, e) in exports.withIndex()) {
            val type = e.type
            if (e.kind != WasmExternKind.FUNCTION || type == null) continue
            val np = type.params.size
            val hasResult = type.results.isNotEmpty()
            functions[e.name] = WasmFunction { args ->
                check(!closed) { "instance is closed" }
                require(args.size == np) { "${e.name} takes $np argument(s), got ${args.size}" }
                for (k in args.indices) slots.putLong(Dispatcher.SLOT0 + k * 8, args[k])
                if (Native.call(handle, idx) != 0) {
                    throw dispatcher.takeFailure() ?: WasmtimeException(Native.takeError(handle) ?: "unknown error")
                }
                if (hasResult) slots.getLong(Dispatcher.SLOT0) else 0L
            }
        }
    }

    override val memory: WasmMemory get() = mem

    override fun function(name: String): WasmFunction? = functions[name]

    override fun close() {
        if (closed) return
        closed = true
        mem.close()
        Native.instanceFree(handle)
    }
}

/**
 * Linear memory through a direct ByteBuffer over Wasmtime's memory. The native side rewrites the header (size, base)
 * whenever control returns to Java, so a stale view (after the memory grew or moved) is replaced on the next access.
 */
private class WasmtimeMemory(private val handle: Long, private val slots: ByteBuffer) : WasmMemory {
    private var view: ByteBuffer = EMPTY
    private var size = -1L
    private var base = 0L
    private var closedPages = -1

    private fun buf(): ByteBuffer {
        if (closedPages >= 0) throw IllegalStateException("instance is closed")
        val s = slots.getLong(0)
        val b = slots.getLong(8)
        if (s != size || b != base) {
            view = (Native.memoryView(handle) ?: EMPTY).order(ByteOrder.LITTLE_ENDIAN)
            size = s
            base = b
        }
        return view
    }

    fun close() {
        closedPages = pages()
        view = EMPTY
    }

    override fun pages(): Int = if (closedPages >= 0) closedPages else (slots.getLong(0) ushr 16).toInt()

    override fun grow(delta: Int): Int {
        if (closedPages >= 0) throw IllegalStateException("instance is closed")
        return Native.memoryGrow(handle, delta)
    }

    override fun read(addr: Int): Byte = buf().get(addr)
    override fun readInt(addr: Int): Int = buf().getInt(addr)
    override fun readLong(addr: Int): Long = buf().getLong(addr)
    override fun readBytes(addr: Int, len: Int): ByteArray = ByteArray(len).also { buf().get(addr, it) }
    override fun writeByte(addr: Int, v: Byte) {
        buf().put(addr, v)
    }
    override fun writeI32(addr: Int, v: Int) {
        buf().putInt(addr, v)
    }
    override fun writeLong(addr: Int, v: Long) {
        buf().putLong(addr, v)
    }
    override fun write(addr: Int, data: ByteArray, offset: Int, length: Int) {
        buf().put(addr, data, offset, length)
    }

    private companion object {
        val EMPTY: ByteBuffer = ByteBuffer.allocateDirect(0)
    }
}
