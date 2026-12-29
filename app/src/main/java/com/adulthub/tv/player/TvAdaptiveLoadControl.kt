package com.adulthub.tv.player

import android.os.SystemClock
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import com.adulthub.tv.diagnostics.AppLog as Log

private const val TAG = "TvBuffer"
private const val MICROS_PER_MS = 1_000L

/** How often the live reserve is re-read; the loader asks many times per second. */
private const val DEFAULT_POLL_INTERVAL_MS = 1_000L

/**
 * The shortest buffer [DefaultLoadControl] ever accepts, mirrored from the `max(minBufferUs,
 * 500_000)` guard inside its `shouldContinueLoading`.
 */
private const val MIN_LOADABLE_BUFFER_US = 500_000L

/** The epoch of a source that does not track the stream, so nothing is ever retired by it. */
private const val NO_EPOCH = Long.MIN_VALUE

/**
 * Whether the committed reserve asks for material the built window would not have asked for.
 *
 * The live path only ever *adds* loading, and only inside limits the player was already built to
 * tolerate, which is what keeps an unverified answer from turning into a stall or into an allocation
 * the heap cannot serve:
 *
 * * [live] must carry the flag the source sets when it allows revision of a running player, and the
 *   watermark it asks for must sit **above** the built one — a shallower advice is a decision for
 *   the next player, never a reason to let this one run short;
 * * both bounds are cut to the built burst limit, so the loader is never asked to fill deeper than
 *   the player was built to hold, which is the only promise its allocation rests on;
 * * an unknown [bitrateBps] means the reserve has no price in bytes, and an unpriced reserve is not
 *   a budget the client may spend;
 * * a [bufferedUs] the player cannot state (unset, or any negative sentinel) means the buffer is not
 *   measurable, and an unmeasurable buffer reads as empty forever — which would ask for material
 *   without end rather than until the watermark is held;
 * * [allocatedBytes] must stay under the byte cost of that burst bound, the same claim the policy
 *   made when it clamped the window to the heap budget.
 *
 * [playbackSpeed] scales the watermark the way `DefaultLoadControl` scales its own: at 2x the player
 * has to hold twice the media time to keep the same playout reserve.
 */
internal fun tvLiveTopUpWanted(
    live: TvBufferWindow,
    built: TvBufferWindow,
    bufferedUs: Long,
    playbackSpeed: Float,
    bitrateBps: Long?,
    allocatedBytes: Long
): Boolean {
    val capMs = built.maxBufferMs.coerceAtLeast(0)
    val watermarkMs = live.minBufferMs.coerceAtMost(capMs)
    val burstMs = live.maxBufferMs.coerceIn(watermarkMs, capMs)
    val byteCost = bytesForMillis(burstMs, bitrateBps)
    val deepens = live.liveReserveAllowed && watermarkMs > built.minBufferMs
    if (!deepens || burstMs <= 0 || byteCost == null || bufferedUs < 0L) return false
    val thresholdUs = watermarkMs.toLong() * MICROS_PER_MS *
        (if (playbackSpeed > 1f) playbackSpeed.toDouble() else 1.0)
    val floorUs = maxOf(MIN_LOADABLE_BUFFER_US, built.minBufferMs.toLong() * MICROS_PER_MS)
    return bufferedUs < maxOf(thresholdUs.toLong(), floorUs) && allocatedBytes < byteCost
}

/**
 * A `DefaultLoadControl` whose refill watermark can still move after the player exists.
 *
 * `DefaultLoadControl` freezes its four durations at build time and exposes no setter, and
 * `ExoPlayer` has no other buffering knob at runtime, so a reserve that arrives while a film is
 * playing has nowhere to go. Rebuilding the player would restart the film, which costs the viewer
 * more than the reserve saves. This wrapper keeps every decision of the built control — the first
 * frame, the resume-after-stall threshold, the burst bound, the allocator, the back buffer — and
 * adds exactly one: while the buffer sits below the committed watermark the loader is asked to top
 * it up, even though the built control considered the profile's own watermark enough.
 *
 * Nothing is ever taken away. When the live answer is missing, unpriced or shallower than the built
 * window, the answer this class gives is the built control's, so a box with no advice behaves
 * exactly as it did before this class existed. Every read is guarded as well: an exception here
 * would stop the loader, and a stopped loader is a frozen picture.
 *
 * [liveEpoch] is what keeps an answer tied to the bytes it was measured on: a window read before a
 * seek, a restart or a film changed in place is dropped rather than spent on the stream after it.
 */
@UnstableApi
class TvAdaptiveLoadControl(
    private val delegate: DefaultLoadControl,
    private val built: TvBufferWindow,
    private val liveWindow: () -> TvBufferWindow?,
    private val bitrateBps: () -> Long?,
    /**
     * Identifies the stream the player is pulling right now, and moves when it does not: a seek,
     * a restart after an error and a film changed in place all bump it. A reserve read under an
     * earlier value was priced against bytes that no longer exist, so it is not acted on — see
     * [currentLiveWindow]. The default never moves, which is the shape every other caller sees.
     */
    private val liveEpoch: () -> Long = { NO_EPOCH },
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val onReserveRevised: (TvBufferWindow) -> Unit = {}
) : LoadControl {

    @Volatile
    private var cached: TvBufferWindow? = null

    /** What was last reported as this player's reserve, so one revision is one report. */
    @Volatile
    private var notifiedMinBufferMs: Int = Int.MIN_VALUE

    /** The stream [cached] was read for, or [NO_EPOCH] while no live source is wired. */
    private var cachedEpoch: Long = NO_EPOCH

    /** When the committed reserve is worth reading again; a comparison, so no subtraction can overflow. */
    private var nextPollAtMs = Long.MIN_VALUE

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        val builtDecision = delegate.shouldContinueLoading(parameters)
        return builtDecision || runCatching { topUpWanted(parameters) }.getOrDefault(false)
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        delegate.shouldStartPlayback(parameters)

    override fun shouldContinuePreloading(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaPeriodId,
        bufferedDurationUs: Long
    ): Boolean = delegate.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

    override fun getAllocator(playerId: PlayerId): Allocator = delegate.getAllocator(playerId)

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        delegate.retainBackBufferFromKeyframe(playerId)

    override fun onPrepared(playerId: PlayerId) = delegate.onPrepared(playerId)

    override fun onStopped(playerId: PlayerId) = delegate.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) = delegate.onReleased(playerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>
    ) = delegate.onTracksSelected(parameters, trackGroups, trackSelections)

    /**
     * The live clause of [shouldContinueLoading], with the bytes the player holds right now.
     *
     * A player that has not been prepared has no allocation state; that is a reason to let the built
     * control decide alone, not a reason to stop loading.
     */
    private fun topUpWanted(parameters: LoadControl.Parameters): Boolean {
        if (streamMoved()) cached = null
        val live = currentLiveWindow()
        val allocated = live?.let {
            runCatching { getAllocator(parameters.playerId).totalBytesAllocated.toLong() }.getOrNull()
        }
        if (live == null || allocated == null) return false
        val wanted = tvLiveTopUpWanted(
            live = live,
            built = built,
            bufferedUs = parameters.bufferedDurationUs,
            playbackSpeed = parameters.playbackSpeed,
            bitrateBps = bitrateBps(),
            allocatedBytes = allocated
        )
        if (wanted) notifyRevised(live)
        return wanted
    }

    /**
     * Whether the player moved to another stretch of bytes since the cached reserve was read.
     *
     * A seek reopens the transfer and a film changed in place replaces it, so a watermark priced
     * against the material before the move describes a buffer that no longer exists — and the
     * buffered duration right after one is near zero, which is precisely when an unfilled old
     * watermark would ask hardest. Dropping the cache is not a re-read: the next committed value
     * still arrives on the poll, so this costs no request and, until it does, the built control
     * decides alone.
     */
    private fun streamMoved(): Boolean {
        val epoch = runCatching { liveEpoch() }.getOrDefault(NO_EPOCH)
        if (epoch == cachedEpoch) return false
        cachedEpoch = epoch
        return true
    }

    /** The committed reserve, re-read on the loader's clock rather than on every one of its ticks. */
    private fun currentLiveWindow(): TvBufferWindow? {
        val now = clock()
        if (now >= nextPollAtMs) {
            nextPollAtMs = now + pollIntervalMs
            cached = runCatching { liveWindow() }.getOrNull()
        }
        return cached
    }

    /**
     * Telemetry has to name the reserve the player is *actually* holding, and once per revision
     * rather than once per loader tick: this field travels with every quality summary the viewer
     * sends, so a chatty writer would only make it mean nothing.
     */
    private fun notifyRevised(live: TvBufferWindow) {
        if (live.minBufferMs == notifiedMinBufferMs) return
        notifiedMinBufferMs = live.minBufferMs
        Log.d(TAG, "live reserve revised to ${live.reserveSeconds}s (${live.telemetryId})")
        onReserveRevised(live)
    }
}
