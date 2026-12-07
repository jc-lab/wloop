// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Runs rust/conformance on the Kotlin host (same content as js/host/test/conformance.test.ts).
package kr.jclab.wloop

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

data class AllocStats(val spanPages: Int, val largeRuns: Int, val largePages: Int, val smallSlots: Int)

fun allocStats(w: Wloop): AllocStats {
    val v = runBlocking { w.callAs<List<Int>>("alloc_stats") }
    return AllocStats(spanPages = v[2], largeRuns = v[3], largePages = v[4], smallSlots = v[5])
}

/** The page count held by the Guest allocator must equal the pages allocated by the Host page manager. */
fun assertPagesBalanced(w: Wloop) {
    allocStats(w) // create the span for the result Vec first
    val g = allocStats(w)
    val h = w.stats()
    assertEquals(h.allocatedPages, g.spanPages + g.largePages, "guest/host page accounting mismatch")
    assertEquals(w.memorySize, (h.basePages + h.grownPages).toLong() * PAGE_SIZE, "guest must not call memory.grow itself")
}

class InstantiationTest {
    @Test
    fun `exposes user exports only`() {
        val (w, _) = load()
        w.use {
            assertTrue(w.module.exportNames.size > 10)
            assertTrue(w.module.exportNames.none { it.startsWith("wloop_") })
            assertEquals(16, w.module.arity("sum16"))
        }
    }

    @Test
    fun `fails clearly when an import is missing`() {
        val e = assertFailsWith<WloopException> {
            WloopModule(Wasm.bytes("wloop_conformance.wasm"), WloopConfig().apply {
                imports { module("app") { function("greet") { _: String -> "" } } }
            })
        }
        assertErr(e, Category.NOT_FOUND, "app\\.add")
    }

    @Test
    fun `one module, many instances`() {
        val p = Probe()
        val m = WloopModule(Wasm.bytes("wloop_conformance.wasm"), WloopConfig().apply { imports = appImports(p) })
        val a = m.instantiate()
        val b = m.instantiate()
        assertEquals(5, a.c("add", 2, 3))
        assertEquals("hello, b", b.c("greet_via_host", "b"))
        a.close()
        assertEquals(2, b.c("add", 1, 1), "closing one instance leaves others working")
        assertErr(assertFailsWith<WloopException> { a.c("add", 1, 1) }, Category.CANCELLED, "closed")
        b.close()
    }
}

class ScalarTest {
    private val w = load().first

    @Test
    fun `i32 u32 bool char f32`() {
        assertEquals(42, w.c("add", 40, 2))
        assertEquals(Int.MIN_VALUE, w.c("add", Int.MAX_VALUE, 1))
        assertEquals(-7, w.c("echo_i32", -7))
        assertEquals(UInt.MAX_VALUE, w.c("echo_u32", UInt.MAX_VALUE))
        assertEquals(true, w.c("echo_bool", true))
        assertEquals(false, w.c("echo_bool", false))
        assertEquals(CodePoint.of("한"), w.c("echo_char", CodePoint.of("한")))
        assertEquals(CodePoint.of("😀"), w.c("echo_char", CodePoint.of("😀")))
        assertEquals(CodePoint.of("x"), w.c("echo_char", 'x'))
        assertEquals(1.5f, w.c("echo_f32", 1.5f))
        assertNull(w.c("nothing"))
    }

    @Test
    fun `i64 u64 inline and boxed`() {
        for (v in listOf(0L, -1L, Int.MAX_VALUE.toLong(), Int.MIN_VALUE.toLong(), Int.MAX_VALUE + 1L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            assertEquals(v, w.c("echo_i64", v), "i64 $v")
        }
        for (v in listOf(0uL, UInt.MAX_VALUE.toULong(), UInt.MAX_VALUE.toULong() + 1u, ULong.MAX_VALUE)) {
            assertEquals(v, w.c("echo_u64", v), "u64 $v")
        }
    }

    @Test
    fun `f64 is boxed and exact`() {
        for (v in listOf(0.1, -1e308, Double.MIN_VALUE, Double.POSITIVE_INFINITY)) assertEquals(v, w.c("echo_f64", v))
        assertTrue((w.c("echo_f64", Double.NaN) as Double).isNaN())
        assertEquals(3.0, w.c("echo_f64", 3), "integer → f64 conversion (spec 2.7)")
    }

    @Test
    fun `encodes Kotlin values to the expected kinds`() {
        val cases = listOf<Pair<Any?, Int>>(
            null to Kind.UNIT, Unit to Kind.UNIT, true to Kind.BOOL,
            1 to Kind.I32, 1.toByte() to Kind.I32, 1.toShort() to Kind.I32, 1u to Kind.U32, 1.toUByte() to Kind.U32,
            1L to Kind.I64, 1uL to Kind.U64, 1f to Kind.F32, 0.5 to Kind.F64, 'x' to Kind.CHAR, CodePoint(1) to Kind.CHAR,
            "s" to Kind.STRING, byteArrayOf(1) to Kind.BYTES, listOf(1) to Kind.LIST, arrayOf("a") to Kind.LIST,
            setOf(1) to Kind.LIST, (1 to "a") to Kind.LIST, intArrayOf(1) to Kind.LIST, WStruct(Codec.CBOR, byteArrayOf()) to Kind.STRUCT,
        )
        for ((v, k) in cases) assertEquals(k.toUInt(), w.c("kind_of", v), "kind of $v")
    }

    @Test
    fun `applies the numeric coercion rules (spec 2_7)`() {
        assertEquals(5u, w.c("echo_u32", 5), "I32 → u32")
        assertEquals(7L, w.c("echo_i64", 7), "I32 → i64")
        assertEquals(7, w.c("echo_i32", 7L), "I64(inline) → i32")
        assertErr(w.err("echo_u32", -1), Category.INVALID_ARGUMENT, "out of range for u32")
        assertErr(w.err("echo_i32", 3000000000u), Category.INVALID_ARGUMENT, "out of range")
        assertErr(w.err("echo_bool", 1), Category.INVALID_ARGUMENT, "expected BOOL, got I32")
        assertErr(w.err("echo_i32", "1"), Category.INVALID_ARGUMENT, "argument 0 \\(v\\)")
    }

    @Test
    fun `passes 16 arguments`() {
        assertEquals(136, w.c("sum16", *Array(16) { it + 1 }))
    }

    @Test
    fun `typed results with callAs`() = runBlocking {
        assertEquals(3L, w.callAs<Long>("add", 1, 2))
        assertErr(assertFailsWith<WloopException> { w.callAs<UByte>("add", 200, 200) }, Category.INVALID_ARGUMENT)
    }
}

class VariableLengthTest {
    private val w = load().first

    @Test
    fun `strings (short, empty, unicode)`() {
        assertEquals("hello", w.c("echo_string", "hello"))
        assertEquals("", w.c("echo_string", ""))
        assertEquals("안녕 🌏", w.c("echo_string", "안녕 🌏"))
        assertEquals(6u, w.c("string_len", "안녕"))
        assertEquals("foobar", w.c("concat", "foo", "bar"))
    }

    @Test
    fun `long form (over 65535 bytes) in both directions`() {
        val big = "x".repeat(70000) + "끝"
        assertEquals(big, w.c("echo_string", big))
        assertEquals(200000, (w.c("repeat", "ab", 100000u) as String).length)
        val data = ByteArray(300000) { (it % 251).toByte() }
        assertContentEquals(data, w.c("echo_bytes", data) as ByteArray)
        assertEquals(data.sumOf { it.toUByte().toLong() }.toULong(), w.c("bytes_sum", data))
        assertEquals(90000u, w.c("string_len", "가".repeat(30000)))
    }

    @Test
    fun `empty bytes`() {
        assertContentEquals(ByteArray(0), w.c("echo_bytes", ByteArray(0)) as ByteArray)
    }

    @Test
    fun lists() = runBlocking {
        assertEquals(listOf("a", "", "다"), w.c("echo_list", listOf("a", "", "다")))
        assertEquals(emptyList<Any?>(), w.c("echo_list", emptyList<String>()))
        assertEquals(-4L, w.c("sum_list", listOf(1, 2L, 3u, -10)))
        val r = w.callAs<List<UInt>>("range_list", 70000u)
        assertEquals(70000, r.size)
        assertEquals(69999u, r.last())
        assertErr(w.err("sum_list", listOf(1, "two")), Category.INVALID_ARGUMENT, "list element 1")
    }

    @Test
    fun structs() {
        val raw = WStruct(Codec.MSGPACK, byteArrayOf(0x93.toByte(), 1, 2, 3))
        assertEquals(raw, w.c("echo_struct", raw))
    }

    @Test
    fun option() = runBlocking {
        assertEquals("n=3", w.c("maybe", 3))
        assertNull(w.c("maybe", -1))
        assertNull(w.callAs<String?>("maybe", -1))
        assertErr(assertFailsWith<WloopException> { w.callAs<String>("maybe", -1) }, Category.INVALID_ARGUMENT, "got UNIT")
    }
}

class ErrorTest {
    @Test
    fun `guest errors become WloopException`() {
        val (w, _) = load()
        assertErr(w.err("fail", 7u, "boom"), Category.GUEST, "^boom$", 7)
        assertErr(w.err("fail_code", 9u), Category.GUEST, code = 9)
        assertEquals(3, w.c("checked_div", 7, 2))
        assertErr(w.err("checked_div", 1, 0), Category.GUEST, "division by zero")
    }

    @Test
    fun `host-side argument errors do not reach the guest`() {
        val (w, _) = load()
        assertErr(w.err("add", 1), Category.INVALID_ARGUMENT, "takes 2 argument")
        assertErr(w.err("no_such_fn"), Category.NOT_FOUND)
        assertErr(w.err("echo_bytes", Any()), Category.INVALID_ARGUMENT, "cannot encode")
        assertEquals(2, w.c("add", 1, 1), "instance still usable")
    }

    @Test
    fun `a panic poisons the instance`() {
        val (w, _) = load()
        assertErr(w.err("panic_now", "kaboom"), Category.TRAP, "guest panicked: (?s).*kaboom")
        assertNotNull(w.poisonedError)
        assertErr(w.err("add", 1, 2), Category.TRAP, "poisoned")
    }
}

class HostImportTest {
    @Test
    fun `borrowed args in, owned results out`() {
        val (w, _) = load()
        assertEquals("hello, wloop", w.c("greet_via_host", "wloop"))
        assertEquals(42, w.c("add_via_host", 20, 22))
        val long = "b".repeat(70000)
        assertEquals(listOf("a", long), w.c("echo_list_via_host", listOf("a", long)))
    }

    @Test
    fun `large borrowed buffers round-trip through the host`() {
        val (w, _) = load()
        for (n in listOf(0u, 1u, 65535u, 65536u, 500000u)) assertEquals(true, w.c("echo_bytes_via_host", n), "n=$n")
    }

    @Test
    fun `host exceptions become Err on the guest side`() {
        val (w, _) = load()
        assertEquals("caught HOST: nope", w.c("fail_via_host", "nope"))
    }

    @Test
    fun `wloop_std provides random bytes and wall-clock time`() {
        val (w, _) = load()
        for (fn in listOf("std_random_bytes", "std_getrandom")) {
            val a = w.c(fn, 70_000u) as ByteArray // more than one 64 KiB chunk
            val b = w.c(fn, 70_000u) as ByteArray
            assertEquals(70_000, a.size, fn)
            assertTrue(!a.contentEquals(b), "$fn: two calls returned the same bytes")
        }
        val ms = w.c("std_unix_time_ms") as Long
        assertTrue(kotlin.math.abs(ms - System.currentTimeMillis()) < 5_000, "$ms")
        val secs = (w.c("std_system_time_secs") as ULong).toLong()
        assertTrue(kotlin.math.abs(secs - System.currentTimeMillis() / 1000) < 5, "$secs")
    }

    @Test
    fun `ERROR detail round-trips in both directions`() {
        val (w, _) = load()
        for (withMessage in listOf(true, false)) {
            val e = w.err("fail_with_detail", "{\"a\":[1,\"b\"]}", withMessage)
            assertErr(e, Category.GUEST, code = 7)
            assertEquals(if (withMessage) "with detail" else null, e.wireMessage)
            assertEquals(WStruct(Codec.JSON, "{\"a\":[1,\"b\"]}".toByteArray()), e.detail)
        }
        assertEquals("9:{\"b\":[1,2]}", w.c("detail_via_host", "{\"b\":[1,2]}"))
    }

    @Test
    fun `unchecked host errors trap the guest`() {
        val (w, _) = load()
        assertErr(w.err("fail_via_host_unchecked", "bad"), Category.TRAP, "app\\.fail failed: HOST\\(0\\): bad")
    }

    @Test
    fun `logs reach the host logger`() {
        val (w, p) = load()
        p.takeLogs()
        w.c("log_message", 2u, "hi from guest")
        w.c("log_message", 4u, "오류")
        assertEquals(listOf(LogLevel.INFO to "hi from guest", LogLevel.ERROR to "오류"), p.takeLogs())
    }

    @Test
    fun `re-entrant calls from a host function are rejected`() {
        var inner: Throwable? = null
        val (w, _) = load(overrides = {
            raw("greet") { call, _ ->
                inner = runCatching { call.instance.callBlocking("add", 1, 2) }.exceptionOrNull()
                call.instance.stats() // queries run directly on the loop
                "ok"
            }
        })
        assertEquals("ok", w.c("greet_via_host", "a"))
        assertErr(inner, Category.INVALID_ARGUMENT, "re-entrant")
    }
}

class MemoryTest {
    @Test
    fun `guest and host page accounting agree`() {
        val (w, _) = load()
        w.c("echo_string", "x".repeat(200000))
        assertPagesBalanced(w)
    }

    @Test
    fun `does not leak across many calls`() {
        val (w, _) = load()
        val big = "y".repeat(100000)
        val list = List(100) { "item-$it" }
        fun round(i: Int) {
            w.c("echo_string", big)
            w.c("echo_list", list)
            w.c("echo_list_via_host", list)
            w.c("echo_i64", 1L shl 62)
            w.c("echo_f64", 1.25)
            w.c("echo_struct", WStruct(Codec.JSON, "{\"i\":$i}".toByteArray()))
            w.err("fail", 1u, "e")
            assertEquals("caught HOST: z", w.c("fail_via_host", "z"))
        }
        repeat(3) { round(it) }
        val before = allocStats(w)
        repeat(300) { round(it) }
        val after = allocStats(w)
        assertEquals(before.smallSlots, after.smallSlots, "small slots leaked")
        assertEquals(before.largeRuns, after.largeRuns, "large runs leaked")
        assertPagesBalanced(w)
    }

    @Test
    fun `allocator stress inside the guest`() {
        val (w, _) = load()
        assertEquals(0u, w.c("alloc_stress", 20000u, 1u, 300000u))
        assertEquals(0u, w.c("alloc_stress", 20000u, 7u, 2000u))
        assertEquals(0, allocStats(w).largeRuns)
        assertPagesBalanced(w)
        val committed = w.stats().committedPages
        assertEquals(0u, w.c("alloc_stress", 20000u, 1u, 300000u))
        assertTrue(w.stats().committedPages <= committed * 1.05, "${w.stats().committedPages} > $committed * 1.05")
    }

    @Test
    fun `memory grows beyond a single page run on demand`() {
        val (w, _) = load()
        assertEquals(true, w.c("hold_mib", 64u))
        assertTrue(w.stats().allocatedPages >= 1024)
        assertPagesBalanced(w)
    }

    @Test
    fun `maxPages is enforced and surfaces as allocation failure`() {
        val (w, _) = load(maxPages = 64)
        assertEquals(false, w.c("hold_mib", 8u))
        assertTrue(w.stats().failures >= 1)
        assertEquals(3, w.c("add", 1, 2))
        assertTrue(w.stats().committedPages <= 64)
    }

    @Test
    fun `host-side encoding fails with OOM when the guest is full`() {
        val (w, _) = load(maxPages = 32)
        assertErr(w.err("echo_bytes", ByteArray(4 shl 20)), Category.OOM)
        assertEquals(2, w.c("add", 1, 1))
    }
}
