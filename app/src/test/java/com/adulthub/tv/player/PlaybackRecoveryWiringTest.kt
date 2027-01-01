package com.adulthub.tv.player

import com.adulthub.tv.SourceContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recovery of a playback is wiring, and wiring is what silently unravels.
 *
 * [PlaybackRecoveryCoordinatorTest] drives the state machine, but nothing there proves that the
 * player manager hands it the playback it is supposed to protect: which headers carry the session,
 * which position a paused film resumes at, and whether a path that ends the playback also ends the
 * retry. Those links are pinned here, on the shipped text.
 */
class PlaybackRecoveryWiringTest {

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

    @Test
    fun `the coordinator owns the retry budget and the manager keeps none of it`() {
        assertEquals("a second owner would schedule the asks twice", 0, SourceContract.occurrences(managerSource, "retryJob"))
        assertEquals(0, SourceContract.occurrences(managerSource, "RetryBudget("))
        assertEquals(0, SourceContract.occurrences(managerSource, "playbackGeneration"))
        assertEquals(
            "one error path, so one decision about retrying it",
            1,
            SourceContract.occurrences(managerSource, "recoveryCoordinator.onPlaybackError(")
        )
        val errored = SourceContract.block(managerSource, "override fun onPlayerError(error: PlaybackException) {")
        assertTrue("the known position is taken before the player idles", errored.contains("updateKnownPosition(exoPlayer.currentPosition)"))
        assertTrue(
            "a retry that was scheduled must not also show the failure",
            errored.indexOf("recoveryCoordinator.onPlaybackError(isTransient(error))") < errored.indexOf("_errorMessage.value = diagnosticMessage")
        )
    }

    @Test
    fun `recovery of the connection is a television behaviour`() {
        assertTrue(
            "the phone keeps the plain retry, so the switch reads the flavour it ships in",
            managerSource.contains("private val enableNetworkRecovery: Boolean = BuildConfig.FLAVOR == \"tv\"")
        )
        val wiring = SourceContract.block(managerSource, "private val recoveryCoordinator = PlaybackRecoveryCoordinator(")
        assertTrue(wiring.contains("enableNetworkRecovery = enableNetworkRecovery"))
        assertTrue(wiring.contains("connectivitySource = activeConnectivitySource"))
        assertTrue("the asks run on the scope of this playback", wiring.contains("scope = coroutineScope"))
    }

    @Test
    fun `an observer the caller handed in is not the one the manager may release`() {
        assertTrue(
            "a build without the recovery never registers an observer it cannot retire",
            managerSource.contains("private val ownsConnectivitySource = connectivitySource == null && enableNetworkRecovery")
        )
        val released = SourceContract.block(managerSource, "fun release() {")
        assertTrue("the observer is retired with the player it watched", released.contains("if (ownsConnectivitySource) {"))
        assertTrue(released.contains("activeConnectivitySource.release()"))
        assertTrue(released.indexOf("recoveryCoordinator.onStopOrRelease()") < released.indexOf("activeConnectivitySource.release()"))
    }

    @Test
    fun `every path that ends a playback also ends the armed recovery`() {
        listOf(
            "fun stop() {",
            "fun release() {",
            "Player.STATE_ENDED -> {"
        ).forEach { header ->
            val body = SourceContract.block(managerSource, header)
            assertTrue(
                "'$header' ends the playback, so a wait for the network that belongs to it must end too",
                body.contains("recoveryCoordinator.onStopOrRelease()")
            )
        }
        assertEquals(3, SourceContract.occurrences(managerSource, "recoveryCoordinator.onStopOrRelease()"))
    }

    @Test
    fun `a pause ends the retry and only the play gesture brings it back`() {
        assertTrue(SourceContract.block(managerSource, "fun pause() {").contains("recoveryCoordinator.onPaused()"))
        // Leaving the screen pauses the player, so the lifecycle retires the asks by itself.
        val wanted = SourceContract.block(managerSource, "override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {")
        assertTrue("a pause the viewer did not ask for still ends the retry", wanted.contains("if (!playWhenReady) {"))
        assertTrue(wanted.contains("recoveryCoordinator.onPaused()"))
        val resumed = SourceContract.block(managerSource, "fun play() {")
        assertTrue(resumed.contains("recoveryCoordinator.onResumedWhenIdle()"))
        assertTrue(
            "a film that failed for good is brought back by the dialog, not by the play key",
            resumed.contains("_errorMessage.value == null")
        )
        assertEquals(2, SourceContract.occurrences(managerSource, "recoveryCoordinator.onPaused()"))
    }

    @Test
    fun `the address a recovery earned is the one the playback keeps`() {
        val started = SourceContract.block(managerSource, "override fun onStartPlayback(target: PlaybackRecoveryCoordinator.Target) {")
        assertTrue(
            "the request must not keep the expired address the recovery replaced",
            started.contains("playbackRequest = currentRequest?.copy(streamUrl = target.streamUrl)")
        )
        assertTrue("the headers, and with them the session, are the ones of this film", started.contains("headers = target.headers"))
        assertTrue(started.contains("streamUrl = target.streamUrl"))
        assertTrue(started.contains("startPositionMs = target.positionMs"))
        assertTrue(
            "a retry is not a new film, so the speed the viewer set stays set",
            started.contains("resetPlaybackSpeed = false")
        )
    }

    @Test
    fun `a retry asks the owner of the playback and never an address the manager does not have`() {
        val wiring = SourceContract.block(managerSource, "private val recoveryCoordinator = PlaybackRecoveryCoordinator(")
        assertTrue("the fallback is the address of this request", wiring.contains("fallbackUrl = request.streamUrl"))
        assertTrue("without a request there is nothing to fall back to", wiring.contains("playbackRequest?.let { request ->"))
        assertFalse(
            "an empty address would reach the player as an invalid url",
            managerSource.contains("orEmpty()")
        )
    }

    @Test
    fun `a new film is handed over with its session headers and a position the player can use`() {
        val prepared = SourceContract.block(managerSource, "fun prepareAndPlay(")
        val named = prepared.indexOf("recoveryCoordinator.onNewMedia(")
        val asked = prepared.indexOf("noteActiveBitrate()")
        assertTrue("the coordinator knows the film before the server is asked about it", named >= 0 && named < asked)
        assertTrue(prepared.contains("headers = copiedHeaders"))
        assertTrue(prepared.contains("positionMs = safeStartMs"))
        assertTrue(
            "the map the headers were copied into is the one handed to the player",
            prepared.indexOf("headers = copiedHeaders") < prepared.indexOf("startPlayback(")
        )
        val switched = SourceContract.block(managerSource, "return suspendCancellableCoroutine { continuation ->")
        assertTrue("the swap retires the retry of the old source", switched.contains("recoveryCoordinator.onQualitySwitchStarted()"))
        assertTrue("the swap leaves the new address to recover from", switched.contains("recoveryCoordinator.onQualityStreamUpdated(streamUrl)"))
        assertTrue(
            "a switch that failed back leaves the address the viewer is watching",
            SourceContract.block(managerSource, "private fun restoreQualitySwitch(pending: PendingQualitySwitch): Boolean {")
                .contains("recoveryCoordinator.onQualityStreamUpdated(pending.previousRequest.streamUrl)")
        )
    }

    @Test
    fun `the position the viewer reached survives an idle player`() {
        val guarded = SourceContract.block(managerSource, "private fun updateKnownPosition(positionMs: Long) {")
        assertTrue("a negative position is not a position", guarded.contains("if (positionMs < 0L) return"))
        assertTrue(
            "an idle player reports zero, and zero would erase where the film stopped",
            guarded.contains("positionMs > 0L || _playbackState.value != Player.STATE_IDLE")
        )
        assertTrue(guarded.contains("recoveryCoordinator.updatePosition(positionMs)"))
        val buffered = SourceContract.block(managerSource, "override fun onIsPlayingChanged(isPlaying: Boolean) {")
        assertTrue("the stopped player cannot overwrite what the running one reported", buffered.contains("updateKnownPosition(exoPlayer.currentPosition)"))
        assertTrue(buffered.contains("notifyPlayerPosition(lastKnownPositionMs)"))
        val seeked = SourceContract.block(managerSource, "fun seekBy(deltaMs: Long) {")
        assertTrue("a seek from an idle player starts from where the film is", seeked.contains("else lastKnownPositionMs"))
        assertTrue(seeked.contains("recoveryCoordinator.updatePosition(target)"))
        assertTrue(SourceContract.block(managerSource, "fun seekTo(positionMs: Long) {").contains("recoveryCoordinator.updatePosition(targetPos)"))
    }

    @Test
    fun `a dead socket and a timeout are failures a retry can answer`() {
        val transient = SourceContract.block(managerSource, "private fun isTransient(error: PlaybackException): Boolean = when (error.errorCode) {")
        assertTrue("a socket that died mid-read is transient", transient.contains("ERROR_CODE_IO_UNSPECIFIED"))
        assertTrue("a transfer that ran out of time is transient", transient.contains("ERROR_CODE_TIMEOUT"))
        assertTrue("the status of the answer still decides for itself", transient.contains("hasTransientHttpStatus(error)"))
        assertEquals(1, SourceContract.occurrences(managerSource, "private fun hasTransientHttpStatus(error: Throwable): Boolean {"))
        val status = SourceContract.block(managerSource, "private fun hasTransientHttpStatus(error: Throwable): Boolean {")
        assertTrue("a server error is retried, a rejected request is not", status.contains("500..599"))
        assertFalse("walking past the cause twice would retry a rejected request", status.contains("while (cause != null) { while"))
    }

    @Test
    fun `the ready of a recovered stream reports the position it recovered to`() {
        val ready = SourceContract.block(managerSource, "Player.STATE_READY -> {")
        assertTrue(ready.contains("recoveryCoordinator.onStreamReady()"))
        assertTrue("the chip of a retry that worked must not outlive it", ready.indexOf("recoveryCoordinator.onStreamReady()") < ready.indexOf("_errorMessage.value = null"))
        assertTrue("the position the player settled on is the known one", ready.contains("updateKnownPosition(exoPlayer.currentPosition)"))
        assertTrue(ready.contains("val currentPos = lastKnownPositionMs"))
    }

    @Test
    fun `the diagnostics still count the retries the viewer never saw`() {
        assertTrue(SourceContract.block(managerSource, "fun getTechnicalInfo(").contains("totalRetryCount = recoveryCoordinator.retryCount"))
    }

    /**
     * What ends the stretch the refund is measured over is a fact about the player, not the budget.
     *
     * The coordinator is never told that the picture stopped: it is told when a poll tick arrives and
     * when the manager stops polling. A rebuffer and a seek both take the player out of the ready and
     * playing state, so the stretch a stable playback is measured over is only as good as that link -
     * and the link is wiring, which is what unravels silently.
     */
    @Test
    fun `a rebuffer ends the stretch the refund is measured over`() {
        val buffered = SourceContract.block(managerSource, "override fun onIsPlayingChanged(isPlaying: Boolean) {")
        assertTrue(
            "the branch that reports the player stopped showing pictures also ends the poll",
            buffered.indexOf("if (isPlaying) {") < buffered.indexOf("stopPositionPolling()")
        )
        val stopped = SourceContract.block(managerSource, "private fun stopPositionPolling() {")
        assertTrue(
            "and the poll that ends with the picture is the one crediting the stretch",
            stopped.contains("recoveryCoordinator.stopTrackingPlayback()")
        )
        assertEquals(
            "one owner of the measurement, so no path can stop it without ending the claim",
            1,
            SourceContract.occurrences(managerSource, "recoveryCoordinator.stopTrackingPlayback()")
        )
        val poll = SourceContract.block(managerSource, "private fun startPositionPolling() {")
        assertTrue(
            "only ready and playing picture is credited, so a seek leaves nothing to refund",
            poll.contains("val watching = _playbackState.value == Player.STATE_READY && _isPlaying.value")
        )
        assertTrue(poll.indexOf("recoveryCoordinator.trackPlayback(now, watching)") < poll.indexOf("delay(POSITION_POLL_INTERVAL_MS)"))
        assertTrue(
            "a seek moves the position the recovery asks for, and cannot move the clock with it",
            SourceContract.block(managerSource, "fun seekTo(positionMs: Long) {").contains("recoveryCoordinator.updatePosition(targetPos)")
        )
    }
}
