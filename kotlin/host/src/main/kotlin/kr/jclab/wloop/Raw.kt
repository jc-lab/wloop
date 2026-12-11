// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Runtime-neutral view of plain wasm: value types, linear memory and raw (non-TV) imports (spec/ABI.md Appendix E).
package kr.jclab.wloop

/** A wasm value type that can cross a raw import. */
enum class WasmValType { I32, I64, F32, F64 }

/** A wasm function signature. */
data class WasmFuncType(val params: List<WasmValType>, val results: List<WasmValType>) {
    override fun toString(): String =
        params.joinToString(", ", "(", ")") { it.name.lowercase() } + " -> " + results.joinToString(", ", "(", ")") { it.name.lowercase() }

    companion object {
        fun of(params: List<WasmValType>, results: List<WasmValType>) = WasmFuncType(params, results)
    }
}

/**
 * A guest's linear memory. Addresses are byte offsets; an access outside the memory throws.
 *
 * Only valid on the thread running the guest (inside a host function), and only until that function returns.
 */
interface WasmMemory {
    /** Current size in 64 KiB pages. */
    fun pages(): Int

    /** Grows by [delta] pages. Returns the previous size in pages, or -1 if it cannot grow. */
    fun grow(delta: Int): Int

    fun read(addr: Int): Byte
    fun readInt(addr: Int): Int
    fun readLong(addr: Int): Long
    fun readBytes(addr: Int, len: Int): ByteArray

    fun writeByte(addr: Int, v: Byte)
    fun writeI32(addr: Int, v: Int)
    fun writeLong(addr: Int, v: Long)
    fun write(addr: Int, data: ByteArray, offset: Int = 0, length: Int = data.size - offset)

    fun readFloat(addr: Int): Float = Float.fromBits(readInt(addr))
    fun readDouble(addr: Int): Double = Double.fromBits(readLong(addr))
    fun writeF32(addr: Int, v: Float) = writeI32(addr, v.toRawBits())
    fun writeF64(addr: Int, v: Double) = writeLong(addr, v.toRawBits())
}

/**
 * Body of a raw import. Values are carried in `Long`s: I32 in the low 32 bits (read it with `toInt()`), I64 as is,
 * F32/F64 as their raw bits (`Float.fromBits(v.toInt())`, `Double.fromBits(v)`; `toRawBits()` the other way).
 * Return one value per declared result (null or an empty array when there are none).
 *
 * Runs on the thread running the guest, while the guest waits. An exception traps the guest.
 */
fun interface WasmHostFunction {
    fun call(memory: WasmMemory, args: LongArray): LongArray?
}

/**
 * An import supplied as it is, outside the TV ABI (see [WloopConfig.rawImports]). [type] must match the guest's
 * declaration exactly; the instance fails to start otherwise.
 *
 * ```kotlin
 * RawHostFunction("env", "__rquickjs_host_now_us", WasmFuncType(listOf(), listOf(WasmValType.F64))) { _, _ ->
 *     longArrayOf((System.currentTimeMillis() * 1000.0).toRawBits())
 * }
 * ```
 */
class RawHostFunction(val module: String, val name: String, val type: WasmFuncType, val body: WasmHostFunction) {
    override fun toString(): String = "RawHostFunction($module.$name: $type)"
}
