package com.adulthub.tv.ui.components

import com.adulthub.tv.data.model.TvItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackPrewarmControllerTest {

    private val dispatcher = StandardTestDispatcher()

    private fun movie(
        id: String,
        providerVideoId: String? = null,
        telegramId: Boolean = false
    ) = TvItem(
        id = if (telegramId) "telegram:$id" else id,
        title = id,
        providerVideoId = providerVideoId
    )

    private class RecordingPrewarm {
        val requested = mutableListOf<String>()

        suspend fun prewarm(videoId: String) {
            requested += videoId
        }
    }

    private fun controller(
        recorder: RecordingPrewarm,
        clock: () -> Long = { 0L }
    ) = PlaybackPrewarmController(
        scope = kotlinx.coroutines.CoroutineScope(dispatcher),
        prewarm = { recorder.prewarm(it) },
        clock = clock
    )

    @Test
    fun `a settled focus fires one prewarm`() = runTest(dispatcher) {
        val recorder = RecordingPrewarm()
        val controller = controller(recorder)

        controller.onItemFocused(movie("-100:5:6", telegramId = true))
        advanceTimeBy(499)
        assertEquals(0, recorder.requested.size)
        advanceTimeBy(1)
        advanceUntilIdle()

        assertEquals(listOf("telegram:-100:5:6"), recorder.requested)
    }

    @Test
    fun `a quick sweep cancels the previous card and keeps only the last focus`() = runTest(dispatcher) {
        val recorder = RecordingPrewarm()
        val controller = controller(recorder)

        controller.onItemFocused(movie("-100:5:6", telegramId = true))
        advanceTimeBy(200)
        controller.onItemFocused(movie("-100:5:7", telegramId = true))
        advanceUntilIdle()

        assertEquals(listOf("telegram:-100:5:7"), recorder.requested)
    }

    @Test
    fun `a prewarmed item is not asked for again inside the dedup window`() = runTest(dispatcher) {
        val recorder = RecordingPrewarm()
        var now = 0L
        val controller = controller(recorder, clock = { now })
        val item = movie("-100:5:6", telegramId = true)

        controller.onItemFocused(item)
        advanceUntilIdle()
        assertEquals(1, recorder.requested.size)

        // Refocus after the debounce, but inside the dedup window.
        now += 10_000
        controller.onItemFocused(item)
        advanceUntilIdle()

        assertEquals(1, recorder.requested.size)

        // Outside the window the hint is sent again.
        now += 300_001
        controller.onItemFocused(item)
        advanceUntilIdle()

        assertEquals(2, recorder.requested.size)
    }

    @Test
    fun `only telegram-backed items are prewarmed`() = runTest(dispatcher) {
        val recorder = RecordingPrewarm()
        val controller = controller(recorder)

        controller.onItemFocused(movie("plain-library-id"))
        advanceUntilIdle()

        assertEquals(0, recorder.requested.size)
    }

    @Test
    fun `a provider video id qualifies even without a telegram id`() = runTest(dispatcher) {
        val recorder = RecordingPrewarm()
        val controller = controller(recorder)

        controller.onItemFocused(movie("web-123", providerVideoId = "-100:5:6"))
        advanceUntilIdle()

        assertEquals(listOf("web-123"), recorder.requested)
    }

    @Test
    fun `an activated item fires the prewarm without the debounce`() = runTest(dispatcher) {
        val recorder = RecordingPrewarm()
        val controller = controller(recorder)

        controller.onItemActivated(movie("-100:5:6", telegramId = true))
        advanceUntilIdle()

        assertEquals(listOf("telegram:-100:5:6"), recorder.requested)
    }

    @Test
    fun `activation cancels a pending focus prewarm of another card`() = runTest(dispatcher) {
        val recorder = RecordingPrewarm()
        val controller = controller(recorder)

        controller.onItemFocused(movie("-100:1:2", telegramId = true))
        advanceTimeBy(100)
        controller.onItemActivated(movie("-100:3:4", telegramId = true))
        advanceUntilIdle()

        assertEquals(listOf("telegram:-100:3:4"), recorder.requested)
    }

    @Test
    fun `activation inside the dedup window stays free`() = runTest(dispatcher) {
        val recorder = RecordingPrewarm()
        var now = 0L
        val controller = controller(recorder) { now }

        controller.onItemActivated(movie("-100:5:6", telegramId = true))
        advanceUntilIdle()
        now += 10_000
        controller.onItemActivated(movie("-100:5:6", telegramId = true))
        advanceUntilIdle()

        assertEquals(1, recorder.requested.size)
    }

    @Test
    fun `activation skips non telegram items`() = runTest(dispatcher) {
        val recorder = RecordingPrewarm()
        val controller = controller(recorder)

        controller.onItemActivated(movie("plain-library-id"))
        advanceUntilIdle()

        assertEquals(0, recorder.requested.size)
    }
}
