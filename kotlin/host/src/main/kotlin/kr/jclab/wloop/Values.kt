// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package kr.jclab.wloop

/**
 * CHAR kind (Unicode scalar value). A separate type because a Kotlin [Char] is a UTF-16 unit and cannot hold characters like 😀.
 * [Char] is also accepted when encoding.
 */
@JvmInline
value class CodePoint(val value: Int) {
    init {
        require(value in 0..0x10ffff && value !in 0xd800..0xdfff) { "invalid code point $value" }
    }

    override fun toString(): String = String(Character.toChars(value))

    companion object {
        fun of(s: String): CodePoint {
            require(s.isNotEmpty() && s.codePointCount(0, s.length) == 1) { "expected a single code point: \"$s\"" }
            return CodePoint(s.codePointAt(0))
        }
    }
}

/** Encoded data with an attached codec (STRUCT). */
class WStruct(val codec: Int, val data: ByteArray) {
    override fun equals(other: Any?): Boolean = other is WStruct && other.codec == codec && other.data.contentEquals(data)
    override fun hashCode(): Int = 31 * codec + data.contentHashCode()
    override fun toString(): String = "WStruct(codec=$codec, ${data.size} bytes)"
}
