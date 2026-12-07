// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Kotlin value ⇄ TV conversion (spec/ABI.md chapters 2 and 5).
//
// Decoded result types:
//   UNIT → null, BOOL → Boolean, I32 → Int, U32 → UInt, F32 → Float, CHAR → CodePoint,
//   I64 → Long, U64 → ULong, F64 → Double, BYTES → ByteArray, STRING → String,
//   STRUCT → WStruct, LIST → List<Any?>, ERROR → WloopException (as a value)
//
// Encoding accepts the types above plus Byte/Short(→ I32), UByte/UShort(→ U32), Char(→ CHAR), Unit(→ UNIT),
// Iterable·Array·Pair·Triple(→ LIST), and Throwable(→ ERROR).
package kr.jclab.wloop

import com.dylibso.chicory.runtime.Memory

/** Channel through which the codec accesses Guest memory. */
internal interface GuestMemory {
    val memory: Memory

    /** wloop_alloc. OOM on failure. */
    fun alloc(size: Int, align: Int): Int
    fun free(ptr: Int, size: Int, align: Int)
    fun freeTv(tv: Tv)
}

private fun bad(msg: String) = WloopException.invalidArgument(msg)

internal object TvCodec {
    // -----------------------------------------------------------------------
    // Encoding (Host → Guest, OWNED). On failure, frees any memory allocated so far.
    // -----------------------------------------------------------------------

    fun encode(m: GuestMemory, v: Any?): Tv = when (v) {
        null, Unit -> Tv.UNIT
        is Boolean -> Tv.of(Kind.BOOL, 0, 0, if (v) 1 else 0)
        is Int -> Tv.of(Kind.I32, 0, 0, v)
        is Short -> Tv.of(Kind.I32, 0, 0, v.toInt())
        is Byte -> Tv.of(Kind.I32, 0, 0, v.toInt())
        is UInt -> Tv.of(Kind.U32, 0, 0, v.toInt())
        is UShort -> Tv.of(Kind.U32, 0, 0, v.toInt())
        is UByte -> Tv.of(Kind.U32, 0, 0, v.toInt())
        is Float -> Tv.of(Kind.F32, 0, 0, v.toRawBits())
        is CodePoint -> Tv.of(Kind.CHAR, 0, 0, v.value)
        is Char -> {
            if (v.isSurrogate()) throw bad("CHAR: unpaired surrogate")
            Tv.of(Kind.CHAR, 0, 0, v.code)
        }
        is Long -> encodeI64(m, v)
        is ULong -> encodeU64(m, v)
        is Double -> encodeBox(m, Kind.F64, v.toRawBits())
        is String -> encodeBytes(m, Kind.STRING, 0, v.toByteArray(Charsets.UTF_8))
        is ByteArray -> encodeBytes(m, Kind.BYTES, 0, v)
        is WStruct -> encodeBytes(m, Kind.STRUCT, (v.codec and 7) shl Flag.CODEC_SHIFT, v.data)
        is Throwable -> encodeError(m, WloopException.fromHost(v))
        is List<*> -> encodeList(m, v)
        is Iterable<*> -> encodeList(m, v.toList())
        is Array<*> -> encodeList(m, v.asList())
        is Pair<*, *> -> encodeList(m, v.toList())
        is Triple<*, *, *> -> encodeList(m, v.toList())
        is IntArray -> encodeList(m, v.asList())
        is LongArray -> encodeList(m, v.asList())
        else -> throw bad("cannot encode value of type ${v.javaClass.name}")
    }

    private fun encodeI64(m: GuestMemory, v: Long): Tv =
        if (v in Int.MIN_VALUE..Int.MAX_VALUE) Tv.of(Kind.I64, Flag.INLINE_SMALL, 0, v.toInt())
        else encodeBox(m, Kind.I64, v)

    private fun encodeU64(m: GuestMemory, v: ULong): Tv =
        if (v <= UInt.MAX_VALUE) Tv.of(Kind.U64, Flag.INLINE_SMALL, 0, v.toInt())
        else encodeBox(m, Kind.U64, v.toLong())

    private fun encodeBox(m: GuestMemory, kind: Int, bits: Long): Tv {
        val p = m.alloc(8, 8)
        m.memory.writeLong(p, bits)
        return Tv.of(kind, Flag.OWNED, 0, p)
    }

    /** (ptr, len) in short/long form. Allocates a new long-form descriptor. */
    private fun ptrLenTv(m: GuestMemory, kind: Int, flags: Int, ptr: Int, n: Int): Tv {
        if (n == 0) return Tv.of(kind, flags, 0, 0)
        if (n <= SHORT_MAX_LEN) return Tv.of(kind, flags, n, ptr)
        val d = m.alloc(8, 4)
        m.memory.writeI32(d, ptr)
        m.memory.writeI32(d + 4, n)
        return Tv.of(kind, flags or Flag.INDIRECT, 0, d)
    }

    private fun encodeBytes(m: GuestMemory, kind: Int, extra: Int, data: ByteArray): Tv {
        val flags = Flag.OWNED or extra
        if (data.isEmpty()) return Tv.of(kind, flags, 0, 0)
        val p = m.alloc(data.size, 1)
        m.memory.write(p, data)
        try {
            return ptrLenTv(m, kind, flags, p, data.size)
        } catch (e: Throwable) {
            m.free(p, data.size, 1) // descriptor allocation failed: free only the data
            throw e
        }
    }

    private fun encodeList(m: GuestMemory, items: List<*>): Tv {
        val n = items.size
        if (n == 0) return Tv.of(Kind.LIST, Flag.OWNED, 0, 0)
        if (n > Int.MAX_VALUE / 8) throw bad("LIST of $n items is too large")
        val done = ArrayList<Tv>(n)
        try {
            for (it in items) done += encode(m, it)
            val p = m.alloc(n * 8, 8)
            for ((i, t) in done.withIndex()) m.memory.writeLong(p + i * 8, t.raw)
            val tv = try {
                ptrLenTv(m, Kind.LIST, Flag.OWNED, p, n)
            } catch (e: Throwable) {
                m.free(p, n * 8, 8)
                throw e
            }
            done.clear()
            return tv
        } finally {
            for (t in done) runCatching { m.freeTv(t) } // only left over on failure
        }
    }

    /** ERROR TV. Uses no memory if there is neither a message nor detail. */
    fun encodeError(m: GuestMemory, e: WloopException): Tv {
        val msg = e.wireMessage
        if (msg == null && e.detail == null) return errorInline(e.categoryId, e.code)
        val message = if (msg == null) Tv.UNIT else encodeBytes(m, Kind.STRING, 0, msg.toByteArray(Charsets.UTF_8))
        var detail = Tv.UNIT
        val rec = try {
            if (e.detail != null) detail = encode(m, e.detail)
            m.alloc(24, 8)
        } catch (err: Throwable) {
            runCatching { m.freeTv(message) }
            runCatching { m.freeTv(detail) }
            throw err
        }
        m.memory.writeI32(rec, e.code)
        m.memory.writeI32(rec + 4, e.categoryId)
        m.memory.writeLong(rec + 8, message.raw)
        m.memory.writeLong(rec + 16, detail.raw)
        return Tv.of(Kind.ERROR, Flag.OWNED, e.categoryId, rec)
    }

    fun errorInline(category: Int, code: Int): Tv = Tv.of(Kind.ERROR, Flag.INLINE_SMALL, category, code)

    /** ERROR TV for returning a Host error to the Guest. Falls back to the memory-free form if encoding fails. */
    fun encodeHostError(m: GuestMemory, e: Throwable): Tv {
        val err = WloopException.fromHost(e)
        return try {
            encodeError(m, err)
        } catch (_: Throwable) {
            errorInline(err.categoryId, err.code)
        }
    }

    // -----------------------------------------------------------------------
    // Decoding (Guest → Host). Always copies and never frees Guest memory.
    // ERROR TVs are returned as WloopException values, not thrown.
    // -----------------------------------------------------------------------

    fun decode(m: GuestMemory, t: Tv): Any? {
        val p = t.payload
        return when (t.kind) {
            Kind.UNIT -> null
            Kind.BOOL -> when (p) {
                0 -> false
                1 -> true
                else -> throw bad("invalid BOOL payload ${p.toUInt()}")
            }
            Kind.I32 -> p
            Kind.U32 -> p.toUInt()
            Kind.F32 -> Float.fromBits(p)
            Kind.CHAR -> {
                if (p !in 0..0x10ffff || p in 0xd800..0xdfff) throw bad("invalid CHAR ${p.toUInt()}")
                CodePoint(p)
            }
            Kind.I64 -> if (t.inline) p.toLong() else readLong(m, p)
            Kind.U64 -> if (t.inline) p.toUInt().toULong() else readLong(m, p).toULong()
            Kind.F64 -> Double.fromBits(readLong(m, p))
            Kind.BYTES -> readSlice(m, t)
            Kind.STRING -> {
                val b = readSlice(m, t)
                val dec = Charsets.UTF_8.newDecoder()
                try {
                    dec.decode(java.nio.ByteBuffer.wrap(b)).toString()
                } catch (_: java.nio.charset.CharacterCodingException) {
                    throw bad("STRING is not valid UTF-8")
                }
            }
            Kind.STRUCT -> WStruct(t.codec, readSlice(m, t))
            Kind.LIST -> {
                val (ptr, n) = ptrLen(m, t)
                checkRange(m, ptr, n.toLong() * 8)
                List(n) { i -> decode(m, Tv(m.memory.readLong(ptr + i * 8))) }
            }
            Kind.ERROR -> decodeError(m, t)
            else -> throw bad("unsupported TV kind ${Kind.name(t.kind)}")
        }
    }

    private fun decodeError(m: GuestMemory, t: Tv): WloopException {
        val c = Category.of(t.aux)
        if (t.inline) return WloopException(c, t.payload, null, null, t.aux)
        val rec = t.payload
        checkRange(m, rec, 24)
        val code = m.memory.readInt(rec)
        val msgTv = Tv(m.memory.readLong(rec + 8))
        val msg = if (msgTv.kind == Kind.STRING) decode(m, msgTv) as String else null
        val detailTv = Tv(m.memory.readLong(rec + 16))
        val detail = if (detailTv.kind == Kind.UNIT) null else decode(m, detailTv)
        return WloopException(c, code, msg, null, t.aux, detail)
    }

    fun checkRange(m: GuestMemory, p: Int, n: Long) {
        val size = m.memory.pages().toLong() * PAGE_SIZE
        val start = p.toUInt().toLong()
        if (start + n > size) throw bad("range [$start, ${start + n}) is out of bounds")
    }

    private fun readLong(m: GuestMemory, p: Int): Long {
        checkRange(m, p, 8)
        return m.memory.readLong(p)
    }

    private fun ptrLen(m: GuestMemory, t: Tv): Pair<Int, Int> {
        if (!t.indirect) return t.payload to t.aux
        checkRange(m, t.payload, 8)
        val n = m.memory.readInt(t.payload + 4)
        if (n < 0) throw bad("length ${n.toUInt()} is too large")
        return m.memory.readInt(t.payload) to n
    }

    /** Returns a copy. */
    private fun readSlice(m: GuestMemory, t: Tv): ByteArray {
        val (p, n) = ptrLen(m, t)
        if (n == 0) return ByteArray(0)
        checkRange(m, p, n.toLong())
        return m.memory.readBytes(p, n)
    }
}
