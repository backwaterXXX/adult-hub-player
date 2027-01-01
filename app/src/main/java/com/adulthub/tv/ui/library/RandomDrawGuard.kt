package com.adulthub.tv.ui.library

import kotlinx.coroutines.Job

/**
 * Ties a draw to the filter set it started with. Leaving that set invalidates the run, so an answer
 * that arrives afterwards is dropped instead of replacing the sample on screen or clearing the
 * spinner of a draw that is still current.
 */
internal class RandomDrawGuard {
    private var generation = 0L
    private var job: Job? = null

    /** Cancels the running draw and starts [start] with the token its answer has to come back with. */
    fun begin(start: (Long) -> Job): Long {
        job?.cancel()
        generation += 1
        val token = generation
        job = start(token)
        return token
    }

    /** Drops the running draw: whatever it answers belongs to filters nobody chose anymore. */
    fun invalidate() {
        job?.cancel()
        job = null
        generation += 1
    }

    fun isCurrent(token: Long): Boolean = token == generation
}
