// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package kr.jclab.wloop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Memory that only simulates the page count. */
private class FakeMemory(var pages: Int, val limit: Int = 65536) : GrowableMemory {
    override fun pages() = pages
    override fun grow(delta: Int): Boolean {
        if (pages + delta > limit) return false
        pages += delta
        return true
    }
}

private fun page(addr: Int) = addr / PAGE_SIZE

class PageManagerTest {
    @Test
    fun `starts managing at the initial memory size`() {
        val pm = PageManager(FakeMemory(17))
        assertEquals(17, pm.basePage)
        assertEquals(17, page(pm.alloc(1, 1)))
        assertEquals(18, pm.stats().committedPages)
    }

    @Test
    fun `grows contiguously for multi-page runs`() {
        val pm = PageManager(FakeMemory(1))
        assertEquals(1, page(pm.alloc(5, 1)))
        assertEquals(6, page(pm.alloc(3, 1)))
        assertEquals(9, pm.stats().committedPages)
    }

    @Test
    fun `honours alignment and keeps the padding free`() {
        val pm = PageManager(FakeMemory(3))
        assertEquals(4, page(pm.alloc(4, 4)))
        assertEquals(listOf(Run(3, 1)), pm.freeRuns())
        assertEquals(3, page(pm.alloc(1, 1)), "padding is reused")
    }

    @Test
    fun `reuses freed runs with best fit and coalesces neighbours`() {
        val pm = PageManager(FakeMemory(0))
        val r = listOf(pm.alloc(2, 1), pm.alloc(1, 1), pm.alloc(4, 1), pm.alloc(1, 1))
        pm.free(r[0], 2)
        pm.free(r[2], 4)
        assertEquals(r[0], pm.alloc(1, 1), "best fit")
        pm.free(r[0], 1)
        pm.free(r[1], 1)
        assertEquals(listOf(Run(0, 7)), pm.freeRuns())
        assertEquals(0, pm.alloc(7, 1))
    }

    @Test
    fun `extends a free tail run instead of growing the full amount`() {
        val pm = PageManager(FakeMemory(0))
        val a = pm.alloc(1, 1)
        val b = pm.alloc(2, 1)
        pm.free(b, 2)
        val c = pm.alloc(5, 1)
        assertEquals(1, page(c))
        assertEquals(6, pm.stats().committedPages)
        pm.free(a, 1)
        pm.free(c, 5)
        assertEquals(listOf(Run(0, 6)), pm.freeRuns())
    }

    @Test
    fun `returns 0 when maxPages would be exceeded`() {
        val pm = PageManager(FakeMemory(2), maxPages = 10)
        assertNotEquals(0, pm.alloc(8, 1))
        assertEquals(0, pm.alloc(1, 1))
        assertEquals(1, pm.stats().failures)
    }

    @Test
    fun `returns 0 when the memory refuses to grow`() {
        val pm = PageManager(FakeMemory(2, limit = 4))
        assertEquals(0, pm.alloc(3, 1))
        assertNotEquals(0, pm.alloc(2, 1))
    }

    @Test
    fun `rejects protocol violations`() {
        val pm = PageManager(FakeMemory(1))
        val a = pm.alloc(2, 1)
        assertFailsWith<PageException> { pm.free(a + 1, 2) }
        assertFailsWith<PageException>("partial free") { pm.free(a, 1) }
        assertFailsWith<PageException>("not a run start") { pm.free(a + PAGE_SIZE, 1) }
        pm.free(a, 2)
        assertFailsWith<PageException>("double free") { pm.free(a, 2) }
        assertFailsWith<PageException> { pm.alloc(0, 1) }
        assertFailsWith<PageException> { pm.alloc(1, 3) }
    }

    @Test
    fun `tracks statistics`() {
        val pm = PageManager(FakeMemory(4))
        val a = pm.alloc(3, 1)
        pm.alloc(1, 1)
        pm.free(a, 3)
        val s = pm.stats()
        assertEquals(listOf(4, 1, 3, 4, 1, 1), listOf(s.basePages, s.allocatedPages, s.freePages, s.highWater, s.allocatedRuns, s.freeRuns))
    }

    @Test
    fun `survives a randomized workload without overlap`() {
        val pm = PageManager(FakeMemory(0), maxPages = 65536)
        var seed = 12345u
        fun rnd(n: Int): Int {
            seed = seed * 1103515245u + 12345u
            return (seed % n.toUInt()).toInt()
        }
        val live = LinkedHashMap<Int, Int>()
        repeat(20000) {
            if (live.isEmpty() || rnd(100) < 55) {
                val n = 1 + rnd(8)
                val a = 1 shl rnd(3)
                val p = page(pm.alloc(n, a))
                assertEquals(0, p % a)
                for ((s, len) in live) assertTrue(p + n <= s || s + len <= p, "overlap")
                live[p] = n
            } else {
                val s = live.keys.elementAt(rnd(live.size))
                pm.free(s * PAGE_SIZE, live.remove(s)!!)
            }
        }
        for ((s, n) in live) pm.free(s * PAGE_SIZE, n)
        assertEquals(0, pm.stats().allocatedPages)
        assertEquals(1, pm.stats().freeRuns, "freeing everything merges into a single run")
    }
}
