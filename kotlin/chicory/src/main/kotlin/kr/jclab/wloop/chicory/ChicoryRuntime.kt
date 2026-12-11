// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop-host on Chicory: compiles wasm to JVM bytecode (or interprets it) and supplies WASI with Chicory's
// WasiPreview1.
package kr.jclab.wloop.chicory

import com.dylibso.chicory.compiler.MachineFactoryCompiler
import com.dylibso.chicory.runtime.ExportFunction
import com.dylibso.chicory.runtime.HostFunction
import com.dylibso.chicory.runtime.ImportValues
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.Machine
import com.dylibso.chicory.runtime.Memory
import com.dylibso.chicory.wasi.WasiExitException
import com.dylibso.chicory.wasi.WasiOptions
import com.dylibso.chicory.wasi.WasiPreview1
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.WasmModule
import com.dylibso.chicory.wasm.types.ExternalType
import com.dylibso.chicory.wasm.types.FunctionImport
import com.dylibso.chicory.wasm.types.FunctionType
import com.dylibso.chicory.wasm.types.ValType
import kr.jclab.wloop.RawHostFunction
import kr.jclab.wloop.WasiConfig
import kr.jclab.wloop.WasmFuncType
import kr.jclab.wloop.WasmHostFunction
import kr.jclab.wloop.WasmMemory
import kr.jclab.wloop.WasmValType
import kr.jclab.wloop.spi.ProcExitException
import kr.jclab.wloop.spi.WasiSetup
import kr.jclab.wloop.spi.WasmExport
import kr.jclab.wloop.spi.WasmExternKind
import kr.jclab.wloop.spi.WasmFunction
import kr.jclab.wloop.spi.WasmImport
import kr.jclab.wloop.spi.WasmInstanceHandle
import kr.jclab.wloop.spi.WasmModuleHandle
import kr.jclab.wloop.spi.WasmRuntime
import java.io.ByteArrayInputStream
import java.security.SecureRandom
import java.time.Clock

/**
 * Runs guests on [Chicory](https://chicory.dev): pure JVM, so it works wherever Java does.
 *
 * Found automatically when it is on the classpath (priority 10, below wloop-host-wasmtime), or set
 * `WloopConfig.runtime = ChicoryRuntime(...)` for other settings.
 *
 * Large guests run slowly here: HotSpot does not JIT-compile a method over 8000 bytes of bytecode, so a big wasm
 * function (such as an interpreter loop) stays in the JVM interpreter. Prefer wloop-host-wasmtime for those.
 */
class ChicoryRuntime(
    /** Compile wasm to JVM bytecode (Chicory compiler). false runs Chicory's interpreter, about 20 times slower. */
    val compile: Boolean = true,
    /**
     * Adjusts each instance's WASI options after the settings of `WloopConfig.wasi`, for anything they do not cover
     * (e.g. `withClock`, `withRandom`, a stdin stream).
     */
    val wasiOptions: WasiOptions.Builder.() -> Unit = {},
) : WasmRuntime {
    override val name: String get() = NAME
    override val priority: Int get() = 10
    override val wasiFunctions: Set<String> get() = WASI_FUNCTIONS

    override fun compile(wasm: ByteArray): WasmModuleHandle = ChicoryModule(Parser.parse(wasm), this)

    override fun toString(): String = "ChicoryRuntime(compile=$compile)"

    companion object {
        const val NAME = "chicory"

        private val WASI_FUNCTIONS: Set<String> by lazy {
            WasiPreview1.builder().build().use { w -> w.toHostFunctions().map { it.name() }.toSet() }
        }
    }
}

/**
 * Wraps a Chicory host function (e.g. one of [WasiPreview1.toHostFunctions]) as a raw import. It only works on
 * [ChicoryRuntime], since it needs Chicory's `Instance`.
 */
fun HostFunction.toRawHostFunction(): RawHostFunction {
    val f = this
    return RawHostFunction(module(), name(), functionType().toWasm() ?: throw IllegalArgumentException("$this: unsupported value type")) { memory, args ->
        val m = memory as? ChicoryMemory ?: throw IllegalStateException("${f.module()}.${f.name()} is a Chicory host function: it needs ChicoryRuntime")
        f.handle().apply(m.instance, *args)
    }
}

private fun ValType.toWasm(): WasmValType? = when (this) {
    ValType.I32 -> WasmValType.I32
    ValType.I64 -> WasmValType.I64
    ValType.F32 -> WasmValType.F32
    ValType.F64 -> WasmValType.F64
    else -> null
}

private fun FunctionType.toWasm(): WasmFuncType? {
    val p = params().map { it.toWasm() ?: return null }
    val r = returns().map { it.toWasm() ?: return null }
    return WasmFuncType(p, r)
}

private class ChicoryModule(val module: WasmModule, val runtime: ChicoryRuntime) : WasmModuleHandle {
    private val types = module.typeSection()
    private val allImports = (0 until module.importSection().importCount()).map { module.importSection().getImport(it) }
    private val funcImports = allImports.filterIsInstance<FunctionImport>()

    override val imports: List<WasmImport> = allImports.map { imp ->
        val ft = (imp as? FunctionImport)?.let { types.getType(it.typeIndex()).toWasm() }
        WasmImport(imp.module(), imp.name(), ft)
    }

    override val exports: List<WasmExport> = (0 until module.exportSection().exportCount()).map { i ->
        val e = module.exportSection().getExport(i)
        when (e.exportType()) {
            ExternalType.FUNCTION -> {
                val idx = e.index()
                val ft = if (idx < funcImports.size) types.getType(funcImports[idx].typeIndex())
                else module.functionSection().getFunctionType(idx - funcImports.size, types)
                WasmExport(e.name(), WasmExternKind.FUNCTION, ft.toWasm())
            }
            ExternalType.MEMORY -> WasmExport(e.name(), WasmExternKind.MEMORY, null)
            ExternalType.TABLE -> WasmExport(e.name(), WasmExternKind.TABLE, null)
            ExternalType.GLOBAL -> WasmExport(e.name(), WasmExternKind.GLOBAL, null)
            else -> WasmExport(e.name(), WasmExternKind.OTHER, null)
        }
    }

    private val machineFactory: ((Instance) -> Machine)? = if (runtime.compile) MachineFactoryCompiler.compile(module)::apply else null

    override fun instantiate(imports: List<WasmHostFunction?>, wasi: WasiSetup?): WasmInstanceHandle {
        val wasiImpl = wasi?.let { newWasi(it, runtime.wasiOptions) }
        try {
            val wasiFunctions = wasiImpl?.toHostFunctions()?.associateBy { it.name() }.orEmpty()
            val holder = ChicoryInstance(wasiImpl)
            val iv = ImportValues.builder()
            for ((k, imp) in allImports.withIndex()) {
                if (imp !is FunctionImport) continue
                val f = imports[k]
                if (f == null) {
                    iv.addFunction(wasiFunctions.getValue(imp.name()))
                    continue
                }
                iv.addFunction(HostFunction(imp.module(), imp.name(), types.getType(imp.typeIndex())) { inst, args ->
                    f.call(holder.memoryOf(inst), args)
                })
            }
            val builder = Instance.builder(module).withImportValues(iv.build())
            machineFactory?.let { mf -> builder.withMachineFactory { mf(it) } }
            holder.instance = builder.build()
            return holder
        } catch (e: Throwable) {
            wasiImpl?.close()
            throw e
        }
    }
}

private class ChicoryInstance(private val wasi: WasiPreview1?) : WasmInstanceHandle {
    lateinit var instance: Instance
    private var mem: ChicoryMemory? = null

    fun memoryOf(inst: Instance): ChicoryMemory = mem ?: ChicoryMemory(inst.memory(), inst).also { mem = it }

    override val memory: WasmMemory get() = memoryOf(instance)

    override fun function(name: String): WasmFunction? {
        val f: ExportFunction = try {
            instance.export(name)
        } catch (_: Exception) {
            return null
        }
        return WasmFunction { args -> call(f, args) }
    }

    private fun call(f: ExportFunction, args: LongArray): Long {
        try {
            val r = f.apply(*args)
            return if (r != null && r.isNotEmpty()) r[0] else 0
        } catch (e: Throwable) {
            val exit = generateSequence(e) { it.cause }.filterIsInstance<WasiExitException>().firstOrNull()
            if (exit != null) throw ProcExitException(exit.exitCode(), e)
            throw e
        }
    }

    override fun close() {
        wasi?.close()
    }
}

/** Chicory's memory as a [WasmMemory]. [instance] is there for Chicory host functions (see [toRawHostFunction]). */
class ChicoryMemory internal constructor(private val m: Memory, val instance: Instance) : WasmMemory {
    override fun pages(): Int = m.pages()
    override fun grow(delta: Int): Int = m.grow(delta)
    override fun read(addr: Int): Byte = m.read(addr)
    override fun readInt(addr: Int): Int = m.readInt(addr)
    override fun readLong(addr: Int): Long = m.readLong(addr)
    override fun readBytes(addr: Int, len: Int): ByteArray = m.readBytes(addr, len)
    override fun writeByte(addr: Int, v: Byte) = m.writeByte(addr, v)
    override fun writeI32(addr: Int, v: Int) = m.writeI32(addr, v)
    override fun writeLong(addr: Int, v: Long) = m.writeLong(addr, v)
    override fun write(addr: Int, data: ByteArray, offset: Int, length: Int) = m.write(addr, data, offset, length)
}

private fun newWasi(setup: WasiSetup, extra: WasiOptions.Builder.() -> Unit): WasiPreview1 {
    val config: WasiConfig = setup.config
    val options = WasiOptions.builder()
        .withArguments(config.args)
        .withStdin(ByteArrayInputStream(config.stdin))
        .withStdout(config.stdout ?: setup.stdout)
        .withStderr(config.stderr ?: setup.stderr)
        .withRandom(SecureRandom())
        .withClock(Clock.systemUTC())
        .withThrowOnExit0(true)
    for ((k, v) in config.env) options.withEnvironment(k, v)
    for ((guest, host) in config.directories) options.withDirectory(guest, host)
    options.extra()
    return WasiPreview1.builder().withOptions(options.build()).build()
}
