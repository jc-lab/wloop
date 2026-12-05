// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Async conformance (spec/ABI.md chapter 6). Same content as js/host/test/async.test.ts.
package kr.jclab.wloop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Whether [live tasks, ready tasks, host waits, outstanding cells] are all 0. */
fun assertQuiescent(w: Wloop) {
    assertEquals(listOf(0u, 0u, 0u, 0u), w.c("rt_stats"), "guest runtime should be idle")
    assertEquals(Pending(0, 0), w.pending())
}

class AsyncExportTest {
    @Test
    fun `complete eagerly without a promise when nothing awaits`() {
        val (w, _) = load()
        assertEquals(42, w.c("ready_now", 21))
        assertQuiescent(w)
    }

    @Test
    fun `sleep then return (timer import)`() {
        val (w, _) = load()
        val t0 = System.nanoTime()
        assertEquals("done", w.c("sleep_then", 30u, "done"))
        assertTrue(System.nanoTime() - t0 >= 25_000_000)
        assertQuiescent(w)
    }

    @Test
    fun `rejections carry guest errors`() {
        val (w, _) = load()
        assertErr(w.err("async_fail", 5u, "nope"), Category.GUEST, "^nope$")
        assertQuiescent(w)
    }

    @Test
    fun `large values cross the async boundary`() {
        val (w, _) = load()
        val data = ByteArray(200_000) { it.toByte() }
        assertContentEquals(data, w.c("async_echo_bytes", 5u, data) as ByteArray)
    }

    @Test
    fun `many concurrent exports on one instance`() = runBlocking {
        val (w, _) = load()
        val results = (0 until 200).map { i -> async { w.call("sleep_then", (1 + i % 7).toUInt(), "v$i") } }.awaitAll()
        assertEquals(List(200) { "v$it" }, results)
        assertQuiescent(w)
    }

    @Test
    fun `Java CompletableFuture API`() {
        val (w, _) = load()
        assertEquals("x", w.callAsync("sleep_then", 1u, "x").get(5, TimeUnit.SECONDS))
        val f = w.callAsync("wait_never")
        eventually("pending") { w.pending().guestPromises == 1 }
        f.cancel(true)
        eventually("cancelled") { w.pending() == Pending(0, 0) }
        assertQuiescent(w)
    }
}

class AsyncHostImportTest {
    @Test
    fun `suspend function → PROMISE_H → resolved in guest`() {
        val (w, _) = load()
        assertEquals(42, w.c("async_add_via_host", 20, 22))
        assertQuiescent(w)
    }

    @Test
    fun `host exception becomes Err in guest`() {
        val (w, _) = load()
        assertEquals("caught HOST: broken", w.c("async_fail_via_host", "broken"))
    }

    @Test
    fun `guest runs host calls concurrently`() {
        val (w, _) = load()
        val elapsed = w.c("parallel_sleeps", 50u, 40u) as Long
        assertTrue(elapsed < 40 * 5, "50 sleeps of 40ms took ${elapsed}ms (should overlap)")
        assertEquals(2L * (99 * 100 / 2), w.c("parallel_host_adds", 100u))
        assertQuiescent(w)
    }

    @Test
    fun `guest timeout cancels the host coroutine`() {
        val (w, p) = load()
        assertErr(w.err("slow_with_timeout", 1000u, 20u), Category.TIMEOUT, "timed out after 20 ms")
        eventually("slow aborted") { p.slowAborted.get() == 1 }
        assertEquals(1, p.slowCalls.get())
        assertQuiescent(w)
        assertEquals(10u, w.c("slow_with_timeout", 10u, 1000u))
        assertQuiescent(w)
    }
}

class CancellationTest {
    @Test
    fun `cancelling the calling coroutine cancels the guest task and its host work`() = runBlocking {
        val (w, p) = load()
        val job = launch(Dispatchers.Default) { w.call("slow_with_timeout", 10_000u, 20_000u) }
        eventually("slow started") { p.slowCalls.get() == 1 }
        job.cancel()
        job.join()
        eventually("slow aborted") { p.slowAborted.get() == 1 }
        assertQuiescent(w)
    }

    @Test
    fun `withTimeout works and cleans up`() = runBlocking {
        val (w, _) = load()
        assertFailsWith<TimeoutCancellationException> { withTimeout(20) { w.call("wait_never") } }
        eventually("cleaned up") { w.pending() == Pending(0, 0) }
        assertQuiescent(w)
    }

    @Test
    fun `an already cancelled coroutine never calls the guest`() = runBlocking {
        val (w, _) = load()
        val job = launch {
            try {
                delay(Long.MAX_VALUE)
            } catch (e: CancellationException) {
                assertFailsWith<CancellationException> { w.call("sleep_then", 1u, "x") }
                throw e
            }
        }
        delay(5)
        job.cancel()
        job.join()
        assertQuiescent(w)
    }

    @Test
    fun `waiting with no pending host work is a DEADLOCK`() {
        val (w, _) = load()
        assertErr(w.err("wait_forever"), Category.DEADLOCK)
        assertQuiescent(w)
    }

    @Test
    fun `deadlock detection can be disabled`() = runBlocking {
        val (w, _) = load(detectDeadlock = false)
        val job = launch(Dispatchers.Default) { w.call("wait_forever") }
        eventually("pending") { w.pending().guestPromises == 1 }
        delay(10)
        assertEquals(1, w.pending().guestPromises)
        job.cancel()
        job.join()
        eventually("cleaned up") { w.pending() == Pending(0, 0) }
        assertQuiescent(w)
    }

    @Test
    fun `a panic in a task fails everything and poisons the instance`() = runBlocking {
        val (w, p) = load()
        val other = async(Dispatchers.Default) { runCatching { w.call("slow_with_timeout", 10_000u, 20_000u) }.exceptionOrNull() }
        eventually("slow started") { p.slowCalls.get() == 1 }
        assertErr(w.err("panic_later", 5u), Category.TRAP, "late panic")
        assertErr(other.await(), Category.TRAP)
        assertNotNull(w.poisonedError)
        eventually("host work cancelled on trap") { p.slowAborted.get() == 1 }
        assertErr(w.err("add", 1, 2), Category.TRAP, "poisoned")
    }

    @Test
    fun `close fails pending calls and cancels host work`() = runBlocking {
        val (w, p) = load()
        val pending = async(Dispatchers.Default) { runCatching { w.call("slow_with_timeout", 10_000u, 20_000u) }.exceptionOrNull() }
        eventually("slow started") { p.slowCalls.get() == 1 }
        w.close()
        assertErr(pending.await(), Category.CANCELLED, "closed")
        eventually("slow aborted") { p.slowAborted.get() == 1 }
        assertErr(w.err("add", 1, 2), Category.CANCELLED, "closed")
    }
}

class SchedulingTest {
    @Test
    fun `YIELD lets other calls in between poll batches`() = runBlocking {
        val (w, _) = load(pollBudget = 4)
        val long = async { w.call("yield_many", 2000u) }
        var served = 0
        while (!long.isCompleted) {
            assertEquals(2, w.call("add", 1, 1))
            served++
        }
        assertEquals(2000u, long.await())
        assertTrue(served > 0, "calls should be served while the guest yields")
        assertQuiescent(w)
    }

    @Test
    fun `background tasks run after the export returns`() {
        val (w, p) = load()
        p.takeLogs()
        w.c("spawn_logger", 10u, "from background")
        eventually("background log") { p.logs.isNotEmpty() }
        assertEquals(listOf(LogLevel.INFO to "from background"), p.takeLogs())
        assertQuiescent(w)
    }

    @Test
    fun `does not leak across many async calls`() = runBlocking {
        val (w, _) = load()
        suspend fun round() {
            (0 until 50).map { async { w.call("async_add_via_host", 1, 2) } }.awaitAll()
            w.call("async_fail_via_host", "x")
            assertErr(runCatching { w.call("async_fail", 1u, "e") }.exceptionOrNull(), Category.GUEST)
            runCatching { w.call("slow_with_timeout", 1000u, 1u) }
        }
        repeat(3) { round() }
        allocStats(w)
        val before = allocStats(w)
        repeat(10) { round() }
        val after = allocStats(w)
        assertEquals(before.smallSlots, after.smallSlots, "small slots leaked")
        assertEquals(before.largeRuns, after.largeRuns, "large runs leaked")
        assertQuiescent(w)
    }
}
