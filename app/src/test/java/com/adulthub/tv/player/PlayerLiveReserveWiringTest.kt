package com.adulthub.tv.player

import com.adulthub.tv.SourceContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wiring the live reserve rests on.
 *
 * [TvAdaptiveLoadControlTest] proves what the wrapper decides and [TvBufferAdviceBindingTest] proves
 * which film an answer belongs to, but neither can show that the player is *built* with the wrapper,
 * that the film is named before the server is asked, or that the reserve cache is retired by the same
 * revision that closes a seek window. Those are wiring, and a wiring clause that goes missing costs a
 * stall the viewer would have to sit through rather than a red assertion, so they are pinned on the
 * shipped text the way [PlayerSeekWindowTeardownTest] pins the teardown.
 *
 * The last case pins the gates the feature is not allowed to cross: the live path has to stay behind
 * a switch that is off, must not be able to ask the backend anything, and must leave preloading to
 * the built control.
 */
class PlayerLiveReserveWiringTest {

    private val managerSource = SourceContract.text(
        "app",
        "src",
        "main",
        "java",
        "com",
        "adulthub",
        "tv",
        "player",
        "PlayerManager.kt"
    )

    private val controlSource = SourceContract.text(
        "app",
        "src",
        "main",
        "java",
        "com",
        "adulthub",
        "tv",
        "player",
        "TvAdaptiveLoadControl.kt"
    )

    private val moduleSource = SourceContract.text(
        "app",
        "src",
        "main",
        "java",
        "com",
        "adulthub",
        "tv",
        "di",
        "AppModule.kt"
    )

    @Test
    fun `the film being streamed is named before the server is asked about it`() {
        val body = SourceContract.block(managerSource, "fun prepareAndPlay(")
        val named = body.indexOf("noteStreamedScope(request)")
        val asked = body.indexOf("noteActiveBitrate()")

        assertTrue("the player has to say which film it is about to pull", named >= 0)
        assertTrue("naming the rate is what asks the backend", asked >= 0)
        // An ask sent first goes out under the session of the film the viewer has just left, and the
        // answer to it describes a stream nobody is pulling.
        assertTrue(
            "the film is named before the one question of this playback is sent",
            named < asked
        )
        assertEquals(1, SourceContract.occurrences(body, "noteStreamedScope(request)"))
    }

    @Test
    fun `only a window the source allowed may replace the built load control`() {
        val body = SourceContract.block(managerSource, "init {")

        assertTrue(
            "the wrapper is built under the permission and not always",
            body.contains("if (bufferWindow.liveReserveAllowed)")
        )
        assertTrue("the built control is what the wrapper delegates to", body.contains("delegate = loadControl"))
        // The player has to be handed the control that may move, not the frozen one it was built with.
        assertTrue(body.contains(".setLoadControl(reserveControl)"))
        assertEquals(1, SourceContract.occurrences(body, ".setLoadControl("))
        assertTrue(
            "without the permission the player gets the built control verbatim",
            Regex("else\\s*\\{\\s*loadControl\\s*}").containsMatchIn(body)
        )
    }

    @Test
    fun `the reserve cache is retired by the revision that closes the seek window`() {
        val body = SourceContract.block(managerSource, "init {")
        assertTrue(
            "a watermark priced before a move is not a watermark for the stream after it",
            body.contains("liveEpoch = { _seekRevision.value }")
        )

        // The same counter has to move on every path that replaces the bytes being pulled: a seek and
        // a prepare (a film changed in place, a retry after an error).
        val seeked = SourceContract.block(managerSource, "if (reason == Player.DISCONTINUITY_REASON_SEEK) {")
        assertTrue(seeked.contains("_seekRevision.update { it + 1 }"))
        val started = SourceContract.block(managerSource, "private fun startPlayback(")
        assertTrue(started.contains("_seekRevision.update { it + 1 }"))
    }

    @Test
    fun `the live read is a lookup and can never ask the backend for anything`() {
        val body = SourceContract.block(managerSource, "private fun liveBufferWindow(")
        assertTrue("only advice builds a revision, never the viewer's own profile", body.contains("TvBufferWindowOrigin.ADVICE"))
        assertTrue("a window the builder would reject is refused here instead", body.contains("isAcceptedByLoadControl()"))
        assertEquals(
            "reading the committed reserve is not a request",
            0,
            SourceContract.occurrences(body, "kick(") + SourceContract.occurrences(body, "refreshNow(")
        )
        assertEquals(
            "the actuator asks for bytes, it never asks the server",
            0,
            SourceContract.occurrences(controlSource, "kick(") + SourceContract.occurrences(controlSource, "refreshNow(")
        )
    }

    @Test
    fun `preloading the next film stays with the built control`() {
        assertTrue(
            "the live path forwards the preload answer instead of deepening it",
            controlSource.contains("delegate.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)")
        )
        assertTrue(
            "the player still only ever buffers the film the viewer is watching",
            !managerSource.contains("Preload")
        )
    }

    @Test
    fun `the live reserve ships switched off and wired to that switch`() {
        assertTrue(
            "the experiment stays off until a box is seen holding the deeper reserve",
            moduleSource.contains("private const val TV_LIVE_BUFFER_RESERVE = false")
        )
        assertTrue("the only wiring of that switch is into the buffer source", moduleSource.contains("liveReserveEnabled = TV_LIVE_BUFFER_RESERVE"))
    }
}
