// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Rules for converting decoded values (Any?) to Kotlin types (including the spec/ABI.md 2.7 numeric conversions).
//
//  - Integer types: accept I32/U32/I64/U64 values that are in range.
//  - Float/Double: float values, or integers that are exactly representable.
//  - nullable types: UNIT → null (Option).
//  - List/Pair/Triple: element-wise conversion of LIST.
//  - An ERROR where another type is expected is thrown.
package kr.jclab.wloop

import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/** Converts a decoded value to T. */
inline fun <reified T> convertTo(value: Any?): T = Convert.to(value, typeOf<T>()) as T

object Convert {
    private fun typeName(v: Any?): String = when (v) {
        null -> "UNIT"
        is List<*> -> "List"
        else -> v.javaClass.simpleName
    }

    /** Converts a decoded value to [type]. INVALID_ARGUMENT on failure. */
    fun to(v: Any?, type: KType): Any? {
        val cls = type.classifier as? KClass<*> ?: throw WloopException.invalidArgument("unsupported target type $type")
        if (v is WloopException && cls != WloopException::class && cls != Throwable::class && cls != Any::class) throw v
        if (v == null) {
            if (type.isMarkedNullable || cls == Unit::class) return if (cls == Unit::class) Unit else null
            throw WloopException.invalidArgument("expected $type, got UNIT")
        }
        fun mismatch(): Nothing = throw WloopException.invalidArgument("expected $type, got ${typeName(v)}")
        fun arg(i: Int): KType = type.arguments.getOrNull(i)?.type ?: typeOf<Any?>()
        return when (cls) {
            Any::class -> v
            Unit::class -> Unit
            Boolean::class -> v as? Boolean ?: mismatch()
            Int::class -> int(v, Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(), type)?.toInt() ?: mismatch()
            Long::class -> int(v, Long.MIN_VALUE, Long.MAX_VALUE, type) ?: mismatch()
            Short::class -> int(v, Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong(), type)?.toShort() ?: mismatch()
            Byte::class -> int(v, Byte.MIN_VALUE.toLong(), Byte.MAX_VALUE.toLong(), type)?.toByte() ?: mismatch()
            UInt::class -> uint(v, UInt.MAX_VALUE.toULong(), type)?.toUInt() ?: mismatch()
            ULong::class -> uint(v, ULong.MAX_VALUE, type) ?: mismatch()
            UShort::class -> uint(v, UShort.MAX_VALUE.toULong(), type)?.toUShort() ?: mismatch()
            UByte::class -> uint(v, UByte.MAX_VALUE.toULong(), type)?.toUByte() ?: mismatch()
            Double::class -> double(v) ?: mismatch()
            Float::class -> float(v) ?: mismatch()
            String::class -> v as? String ?: mismatch()
            ByteArray::class -> v as? ByteArray ?: mismatch()
            CodePoint::class -> v as? CodePoint ?: mismatch()
            WStruct::class -> v as? WStruct ?: mismatch()
            WloopException::class, Throwable::class -> v as? WloopException ?: mismatch()
            List::class, Collection::class, Iterable::class -> {
                val items = v as? List<*> ?: mismatch()
                items.mapIndexed { i, it -> element(i) { to(it, arg(0)) } }
            }
            Pair::class -> {
                val items = v as? List<*> ?: mismatch()
                if (items.size != 2) mismatch()
                Pair(element(0) { to(items[0], arg(0)) }, element(1) { to(items[1], arg(1)) })
            }
            Triple::class -> {
                val items = v as? List<*> ?: mismatch()
                if (items.size != 3) mismatch()
                Triple(element(0) { to(items[0], arg(0)) }, element(1) { to(items[1], arg(1)) }, element(2) { to(items[2], arg(2)) })
            }
            else -> if (cls.isInstance(v)) v else mismatch()
        }
    }

    private inline fun <T> element(i: Int, f: () -> T): T = try {
        f()
    } catch (e: WloopException) {
        if (e.category != Category.INVALID_ARGUMENT) throw e
        throw WloopException.invalidArgument("list element $i: ${e.message}")
    }

    /** Integer-kind value checked against a signed range. null if not an integer. */
    private fun int(v: Any, min: Long, max: Long, type: KType): Long? {
        val value: Long = when (v) {
            is Int -> v.toLong()
            is Long -> v
            is UInt -> v.toLong()
            is ULong -> if (v > Long.MAX_VALUE.toULong()) throw outOfRange(v, type) else v.toLong()
            else -> return null
        }
        if (value < min || value > max) throw outOfRange(v, type)
        return value
    }

    private fun uint(v: Any, max: ULong, type: KType): ULong? {
        val value: ULong = when (v) {
            is Int -> if (v < 0) throw outOfRange(v, type) else v.toULong()
            is Long -> if (v < 0) throw outOfRange(v, type) else v.toULong()
            is UInt -> v.toULong()
            is ULong -> v
            else -> return null
        }
        if (value > max) throw outOfRange(v, type)
        return value
    }

    private fun outOfRange(v: Any, type: KType) = WloopException.invalidArgument("value $v out of range for $type")

    private fun double(v: Any): Double? = when (v) {
        is Double -> v
        is Float -> v.toDouble()
        else -> exactInt(v)?.takeIf { kotlin.math.abs(it) <= 9007199254740992.0 }
    }

    private fun float(v: Any): Float? = when (v) {
        is Float -> v
        is Double -> v.toFloat()
        else -> exactInt(v)?.let { d -> d.toFloat().takeIf { it.toDouble() == d } }
    }

    private fun exactInt(v: Any): Double? = when (v) {
        is Int -> v.toDouble()
        is Long -> v.toDouble().takeIf { it.toLong() == v && it != 9.223372036854775807E18 }
        is UInt -> v.toDouble()
        is ULong -> v.toDouble().takeIf { it < 1.8446744073709552E19 && it.toULong() == v }
        else -> null
    }
}
