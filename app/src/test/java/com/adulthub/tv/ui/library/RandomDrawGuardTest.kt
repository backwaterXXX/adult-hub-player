package com.adulthub.tv.ui.library

import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guard a channel draw is handed to. The duration or the label filter can change while a request
 * is running, and an answer that comes back afterwards belongs to filters nobody chose anymore.
 */
class RandomDrawGuardTest {

    @Test
    fun `the token of a running draw is current until something replaces it`() {
        val guard = RandomDrawGuard()
        var started = 0

        val token = guard.begin {
            ++started
            Job()
        }

        assertEquals(1, started)
        assertTrue(guard.isCurrent(token))
    }

    @Test
    fun `beginning a new draw cancels the one it replaces`() {
        val guard = RandomDrawGuard()
        val previous = Job()
        guard.begin { _ -> previous }

        val current = guard.begin { _ -> Job() }

        assertTrue("the superseded request has to be cancelled, not merely ignored", previous.isCancelled)
        assertTrue(guard.isCurrent(current))
    }

    @Test
    fun `invalidating retires an answer that arrives after the filters moved on`() {
        val guard = RandomDrawGuard()
        val running = Job()
        val token = guard.begin { _ -> running }

        guard.invalidate()

        assertTrue(running.isCancelled)
        assertFalse(guard.isCurrent(token))
    }

    @Test
    fun `tokens never repeat, so a stale answer cannot match the run in front of the viewer`() {
        val guard = RandomDrawGuard()
        val tokens = (1..20).map { guard.begin { _ -> Job() } }

        assertEquals(20, tokens.distinct().size)
        assertTrue(guard.isCurrent(tokens.last()))
        assertFalse(guard.isCurrent(tokens.first()))
    }
}
