// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Tagged Value constants and bit operations (spec/ABI.md chapter 2, appendix A).
package kr.jclab.wloop

/** wloop ABI version supported by this host. */
const val ABI_VERSION: Int = 1

/** wasm page size (64 KiB). */
const val PAGE_SIZE: Int = 65536

internal const val SHORT_MAX_LEN = 0xffff

/** Upper 8 bits of a TV. */
object Kind {
    const val UNIT = 0x00
    const val BOOL = 0x01
    const val I32 = 0x02
    const val U32 = 0x03
    const val F32 = 0x04
    const val CHAR = 0x05
    const val I64 = 0x08
    const val U64 = 0x09
    const val F64 = 0x0a
    const val BYTES = 0x10
    const val STRING = 0x11
    const val STRUCT = 0x12
    const val LIST = 0x13
    const val HANDLE = 0x20
    const val PROMISE_G = 0x30
    const val PROMISE_H = 0x31
    const val ERROR = 0x3f

    private val names = mapOf(
        UNIT to "UNIT", BOOL to "BOOL", I32 to "I32", U32 to "U32", F32 to "F32", CHAR to "CHAR",
        I64 to "I64", U64 to "U64", F64 to "F64", BYTES to "BYTES", STRING to "STRING", STRUCT to "STRUCT",
        LIST to "LIST", HANDLE to "HANDLE", PROMISE_G to "PROMISE_G", PROMISE_H to "PROMISE_H", ERROR to "ERROR",
    )

    fun name(kind: Int): String = names[kind] ?: "UNKNOWN(0x${kind.toString(16)})"
}

/** Encoding of STRUCT data. */
object Codec {
    const val RAW = 0
    const val MSGPACK = 1
    const val CBOR = 2
    const val JSON = 3
}

internal object Flag {
    const val OWNED = 0x01
    const val INDIRECT = 0x02
    const val CODEC_MASK = 0x1c
    const val CODEC_SHIFT = 2
    const val INLINE_SMALL = 0x20
}

/** 64-bit Tagged Value: kind(8) | flags(8) | aux(16) | payload(32). */
@JvmInline
internal value class Tv(val raw: Long) {
    val kind: Int get() = (raw ushr 56).toInt() and 0xff
    val flags: Int get() = (raw ushr 48).toInt() and 0xff
    val aux: Int get() = (raw ushr 32).toInt() and 0xffff
    val payload: Int get() = raw.toInt()
    val owned: Boolean get() = flags and Flag.OWNED != 0
    val inline: Boolean get() = flags and Flag.INLINE_SMALL != 0
    val indirect: Boolean get() = flags and Flag.INDIRECT != 0
    val codec: Int get() = (flags and Flag.CODEC_MASK) shr Flag.CODEC_SHIFT

    companion object {
        val UNIT = Tv(0)

        fun of(kind: Int, flags: Int, aux: Int, payload: Int): Tv = Tv(
            (kind.toLong() and 0xff shl 56) or (flags.toLong() and 0xff shl 48) or
                (aux.toLong() and 0xffff shl 32) or (payload.toLong() and 0xffffffffL),
        )
    }
}
