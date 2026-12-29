package com.adulthub.tv.ui.player

import com.adulthub.tv.SourceContract
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where the retirement of a pending seek is wired.
 *
 * [PlayerSeekSupersessionTest] proves that cancelling a coordinator is enough to retire its pending range.
 * That only holds while the screen actually calls it, and the call sites are Compose effects and a lifecycle
 * observer - no JVM test can compose them. They are pinned on the shipped text instead, including the order
 * inside the branch that leaves to background: a cancel that runs after the pause has already let the quiet
 * window elapse.
 */
class PlayerSeekTriggerWiringTest {

    private val screen = SourceContract.text(
        "app", "src", "main", "java", "com", "adulthub", "tv", "ui", "player", "PlayerScreen.kt"
    )

    private val effects = SourceContract.text(
        "app", "src", "main", "java", "com", "adulthub", "tv", "ui", "player", "PlayerScreenEffects.kt"
    )

    @Test
    fun `the coordinator belongs to one material and one reporting session`() {
        assertTrue(
            "a new material has to compose a coordinator of its own",
            screen.contains("remember(playerManager, itemId, seekCoordinatorKey)")
        )
        assertTrue(
            "the session a seek reports into is taken once per coordinator",
            screen.contains("Triple(readyState?.playbackRequestId, reportingSessionId, seekStepSec)")
        )
    }

    @Test
    fun `a replaced or disposed playback cancels the coordinator of the old one`() {
        val body = SourceContract.block(screen, "DisposableEffect(playerManager, seekCoordinator) {")
        assertTrue(
            "the player announces the replacement so the pending range of the previous film dies with it",
            body.contains("playerManager.onPlaybackReplaced = cancelPendingSeek")
        )
        assertTrue(
            "leaving the coordinator cancels it instead of letting its timer outlive the film",
            body.contains("onDispose {") && body.contains("seekCoordinator.cancelPending()")
        )
    }

    @Test
    fun `going to background cancels the pending seek before pausing`() {
        val body = SourceContract.block(
            effects,
            "if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {"
        )
        val cancelled = body.indexOf("latestCancelPendingSeek()")
        val paused = body.indexOf("playerManager.pause()")

        assertTrue("the lifecycle branch must cancel the pending seek", cancelled >= 0)
        assertTrue("the lifecycle branch must pause the player", paused >= 0)
        assertTrue("a cancel after the pause would let the quiet window elapse first", cancelled < paused)
    }

    @Test
    fun `a film that ends or fails cancels before the next playback takes over`() {
        val ended = SourceContract.block(
            effects,
            "if (viewModel.onPlaybackEnded(playerManager.currentPositionMs.value, session)) {"
        )
        assertTrue(
            "the random film must not inherit the target of the film that ended",
            ended.contains("latestCancelPendingSeek()")
        )

        val loading = SourceContract.block(effects, "LaunchedEffect(isLoadingRandom) {")
        assertTrue(
            "resolving the next film retires the pending seek of the current one",
            loading.contains("latestCancelPendingSeek()")
        )

        val failed = SourceContract.block(effects, "LaunchedEffect(uiState is PlayerUiState.Error) {")
        assertTrue(
            "a playback error retires the pending seek with the playback",
            failed.contains("latestCancelPendingSeek()")
        )
    }

    @Test
    fun `every effect that can end a playback is given the cancellation`() {
        assertTrue(
            "the lifecycle, the playback and the dialog effects all cancel through the current coordinator",
            SourceContract.occurrences(screen, "onCancelPendingSeek = cancelPendingSeek") >= 3
        )
    }

    @Test
    fun `a coordinator never unregisters the hooks of the one that replaced it`() {
        val body = SourceContract.block(screen, "DisposableEffect(playerManager, seekCoordinator) {")

        assertTrue(
            "the player position feeds the preview of this coordinator only",
            screen.contains("playerManager.onPlayerPositionChanged = playerPositionCallback")
        )
        assertTrue(
            "an outgoing coordinator clears the replacement hook only while it is still the installed one",
            body.contains("if (playerManager.onPlaybackReplaced === cancelPendingSeek)")
        )
        assertTrue(
            "the same guard keeps an outgoing position callback from clearing the new one",
            body.contains("if (playerManager.onPlayerPositionChanged === playerPositionCallback)")
        )
    }
}
