package com.adulthub.tv.ui.components

import androidx.compose.runtime.compositionLocalOf
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.repository.BoundedLruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Reports that a movie card gained focus, so its stream can be prewarmed.
 * Cards read this instead of taking another callback parameter, the same
 * way they read [LocalLowRamMode].
 */
val LocalPlaybackPrewarm = compositionLocalOf<(TvItem) -> Unit> { {} }

/**
 * Reports that a movie card was activated (clicked): the user is on the way
 * into the player, so the prewarm must leave immediately, without the focus
 * debounce. tv-material3 cards do not propagate focus events to ancestor
 * modifiers reliably, so this click-time hint is the dependable path.
 */
val LocalPlaybackActivatePrewarm = compositionLocalOf<(TvItem) -> Unit> { {} }

/** How long a focus has to settle before the prewarm request fires. */
private const val FOCUS_DEBOUNCE_MS = 500L

/** How long one item stays exempt after a prewarm request. */
private const val DEDUP_WINDOW_MS = 300_000L

private const val RECENT_LIMIT = 256

/**
 * Turns focus events into debounced, deduped prewarm hints.
 *
 * A D-pad sweep over the grid fires one focus per card; only a focus that
 * settles for [focusDebounceMs] sends a request, and an item that was
 * prewarmed within [dedupWindowMs] is not asked for again. The server
 * deduplicates too, this keeps the requests off the network entirely.
 */
class PlaybackPrewarmController(
    private val scope: CoroutineScope,
    private val prewarm: suspend (String) -> Unit,
    private val focusDebounceMs: Long = FOCUS_DEBOUNCE_MS,
    private val dedupWindowMs: Long = DEDUP_WINDOW_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private var pending: Job? = null
    private val recent = BoundedLruCache<String, Long>(RECENT_LIMIT)

    fun onItemFocused(item: TvItem) {
        // Only Telegram-backed items open straight into the player; other
        // cards have nothing a prewarm could warm.
        if (item.providerVideoId == null && !item.id.startsWith("telegram:")) return
        val now = clock()
        val lastAt = recent[item.id]
        if (lastAt != null && now - lastAt < dedupWindowMs) return
        pending?.cancel()
        pending = scope.launch {
            delay(focusDebounceMs)
            recent[item.id] = clock()
            // The prewarm lambda never throws: a hint is silent, playback
            // reports the real failures.
            prewarm(item.id)
        }
    }

    /**
     * Activation (a click) means the player opens within moments: skip the
     * focus debounce and send the hint now. The dedup window still applies,
     * so a click on a just-warmed item stays free.
     *
     * DIAGNOSTIC BUILD: returns what happened ("sent"/"skipped:...") so the
     * on-screen toast can show where the hint dies; revert with the toasts.
     */
    @Suppress("ReturnCount")
    fun onItemActivated(item: TvItem): String {
        if (item.providerVideoId == null && !item.id.startsWith("telegram:")) {
            return "skipped:filtered"
        }
        val now = clock()
        val lastAt = recent[item.id]
        if (lastAt != null && now - lastAt < dedupWindowMs) {
            return "skipped:dedup"
        }
        recent[item.id] = now
        pending?.cancel()
        pending = scope.launch {
            prewarm(item.id)
        }
        return "sent"
    }
}
