package com.adulthub.tv.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The duration buckets must tile the whole-second line the catalogue filters on with no gap and no
 * overlap at the 15 and 60 minute edges (checked ±1s) and for missing data, per the backend v0.8.39
 * contract: closed integer `min_duration`/`max_duration` where a value <= 0 drops that bound. The
 * bucket split follows the `<15m` / `15–60m` / `60m+` labels on whole minutes (also the Desktop rule),
 * so the whole 60th minute stays MEDIUM and LONG starts at 61:00.
 */
class DurationFilterTest {

    @Test
    fun `the three windows tile the positive second line exactly`() {
        assertEquals(null to null, DurationFilter.ALL.serverWindow())
        assertEquals(null to 899, DurationFilter.SHORT.serverWindow())
        assertEquals(900 to 3659, DurationFilter.MEDIUM.serverWindow())
        assertEquals(3660 to null, DurationFilter.LONG.serverWindow())
    }

    @Test
    fun `the fifteen minute edge keeps 899 short and moves 900 into medium`() {
        assertTrue(DurationFilter.SHORT.acceptsDurationSeconds(899.0))
        assertFalse(DurationFilter.MEDIUM.acceptsDurationSeconds(899.0))
        assertFalse(DurationFilter.SHORT.acceptsDurationSeconds(900.0))
        assertTrue(DurationFilter.MEDIUM.acceptsDurationSeconds(900.0))
        assertTrue(DurationFilter.MEDIUM.acceptsDurationSeconds(901.0))
    }

    @Test
    fun `the sixty minute edge keeps the whole sixty in medium and starts long at sixty one`() {
        assertTrue(DurationFilter.MEDIUM.acceptsDurationSeconds(3599.0))
        assertTrue(DurationFilter.MEDIUM.acceptsDurationSeconds(3600.0))
        assertTrue(DurationFilter.MEDIUM.acceptsDurationSeconds(3601.0))
        assertFalse(DurationFilter.LONG.acceptsDurationSeconds(3601.0))
        assertTrue(DurationFilter.MEDIUM.acceptsDurationSeconds(3659.0))
        assertFalse(DurationFilter.LONG.acceptsDurationSeconds(3659.0))
        assertFalse(DurationFilter.MEDIUM.acceptsDurationSeconds(3660.0))
        assertTrue(DurationFilter.LONG.acceptsDurationSeconds(3660.0))
        assertTrue(DurationFilter.LONG.acceptsDurationSeconds(3661.0))
    }

    @Test
    fun `every positive whole second falls in exactly one bucket`() {
        val seconds = (1..4000) + (5000..5010) + listOf(100_000, 1_000_000)
        for (second in seconds) {
            val matching = listOf(DurationFilter.SHORT, DurationFilter.MEDIUM, DurationFilter.LONG)
                .count { it.acceptsDurationSeconds(second.toDouble()) }
            assertEquals("second $second", 1, matching)
        }
    }

    @Test
    fun `the label predicate agrees with the window the request sends`() {
        for (filter in listOf(DurationFilter.SHORT, DurationFilter.MEDIUM, DurationFilter.LONG)) {
            val (min, max) = filter.serverWindow()
            for (second in 0..5000) {
                val inWindow = second > 0 &&
                    (min == null || second >= min) &&
                    (max == null || second <= max)
                assertEquals(
                    "filter $filter second $second",
                    inWindow,
                    filter.acceptsDurationSeconds(second.toDouble())
                )
            }
        }
    }

    @Test
    fun `missing and non positive durations match no bounded bucket but stay visible in all`() {
        for (filter in listOf(DurationFilter.SHORT, DurationFilter.MEDIUM, DurationFilter.LONG)) {
            assertFalse("$filter null", filter.acceptsDurationSeconds(null))
            assertFalse("$filter zero", filter.acceptsDurationSeconds(0.0))
            assertFalse("$filter negative", filter.acceptsDurationSeconds(-5.0))
        }
        assertTrue(DurationFilter.ALL.acceptsDurationSeconds(null))
        assertTrue(DurationFilter.ALL.acceptsDurationSeconds(0.0))
    }

    @Test
    fun `a fractional second floors to the integer the backend compares on`() {
        assertTrue(DurationFilter.SHORT.acceptsDurationSeconds(899.7))
        assertFalse(DurationFilter.MEDIUM.acceptsDurationSeconds(899.7))
        assertTrue(DurationFilter.MEDIUM.acceptsDurationSeconds(3659.9))
        assertFalse(DurationFilter.LONG.acceptsDurationSeconds(3659.9))
    }

    @Test
    fun `windows are derived from the shared edges so neighbours never overlap or gap`() {
        assertEquals(SHORT_UPPER_SECONDS, DurationFilter.SHORT.serverWindow().second?.plus(1))
        assertEquals(SHORT_UPPER_SECONDS, DurationFilter.MEDIUM.serverWindow().first)
        assertEquals(LONG_LOWER_SECONDS, DurationFilter.MEDIUM.serverWindow().second?.plus(1))
        assertEquals(LONG_LOWER_SECONDS, DurationFilter.LONG.serverWindow().first)
    }
}
