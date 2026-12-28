package com.adulthub.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How much playback material the heap of a TV box may be asked to hold.
 *
 * A set-top box reports a growth limit it can rarely reach and runs the decoder in the same
 * process, so the rule works on headroom rather than on the limit, and it is deliberately
 * smaller on a device the platform itself calls low-memory. Null is a real answer here: it means
 * the device could not be characterized, and the policy then refuses to deepen past the profile
 * the viewer chose.
 */
class TvBufferBudgetTest {

    private val mib = 1_048_576L
    private val eightMbps = 8_000_000L

    @Test
    fun `the reserve is a share of the free heap and not of the growth limit`() {
        val maxHeap = 256L * mib
        val used = 200L * mib

        val budget = tvBufferByteBudget(maxHeap, used, lowRamMode = false)

        // A quarter of the *limit* would be 64 MiB, more than four times what is actually free.
        assertEquals(14L * mib, budget)
        assertTrue(budget!! < maxHeap / 4L)
    }

    @Test
    fun `a device the platform calls low memory gets a smaller share`() {
        val maxHeap = 256L * mib
        val used = 96L * mib

        val normal = tvBufferByteBudget(maxHeap, used, lowRamMode = false)!!
        val lowRam = tvBufferByteBudget(maxHeap, used, lowRamMode = true)!!

        assertEquals(40L * mib, normal)
        assertEquals(16L * mib, lowRam)
        assertTrue(lowRam < normal)
    }

    @Test
    fun `a nearly exhausted heap still buffers one block instead of nothing`() {
        // The server streams in 512 KiB blocks and will not starve a reader below one of them.
        assertEquals(524_288L, tvBufferByteBudget(256L * mib, 254L * mib, lowRamMode = false))
        assertEquals(524_288L, tvBufferByteBudget(256L * mib, 256L * mib, lowRamMode = true))
    }

    @Test
    fun `the budget never exceeds the cache the backend itself is willing to keep`() {
        val roomy = tvBufferByteBudget(8L * 1_024L * mib, 0L, lowRamMode = false)

        assertEquals(128L * mib, roomy)
    }

    @Test
    fun `a runtime that states no limit is unknown rather than infinite`() {
        assertNull(tvBufferByteBudget(Long.MAX_VALUE, 0L, lowRamMode = false))
        assertNull(tvBufferByteBudget(0L, 0L, lowRamMode = false))
        assertNull(tvBufferByteBudget(-1L, 0L, lowRamMode = false))
    }

    @Test
    fun `the floor is a real duration and an unknown budget is no duration at all`() {
        assertEquals(524_288L, tvBufferByteBudget(16L * mib, 16L * mib, lowRamMode = true))
        assertTrue(budgetSeconds(524_288L, eightMbps)!! > 0.0)
        assertNull(budgetSeconds(tvBufferByteBudget(Long.MAX_VALUE, 0L, lowRamMode = false), eightMbps))
    }
}
