package com.adulthub.tv.player

import com.adulthub.tv.data.local.BufferProfile
import kotlin.math.roundToInt

/** Which evidence produced the durations in a [TvBufferWindow]. */
enum class TvBufferWindowOrigin { MANUAL, ADVICE }

/**
 * The five durations [androidx.media3.exoplayer.DefaultLoadControl] is built with, and why.
 *
 * Media3 1.11 asserts `0 <= bufferForPlaybackMs`, `minBufferMs >= bufferForPlaybackMs`,
 * `minBufferMs >= bufferForPlaybackAfterRebufferMs` and `maxBufferMs >= minBufferMs`, and it
 * throws while the builder runs. A window that breaks that chain would take the player down
 * instead of only changing the buffering, so every producer here hands over [normalized]
 * output and the policy keeps the chain even while clamping to a memory budget.
 *
 * With `prioritizeTimeOverSizeThresholds(true)` — what `PlayerManager` already sets — the
 * durations split by who waits for them:
 *
 * * `playbackStartMs` is the first frame and is never taken from the server, so advice cannot
 *   delay a start;
 * * `rebufferMs` is the resume threshold after a stall *and* after a seek that needs
 *   refilling, so it is capped by the profile the viewer chose;
 * * `minBufferMs` is the watermark the player refills to, i.e. the adaptive reserve itself;
 * * `maxBufferMs` bounds one loading burst;
 * * `backBufferMs` is retained material for seek-back.
 */
data class TvBufferWindow(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val playbackStartMs: Int,
    val rebufferMs: Int,
    val backBufferMs: Int,
    val origin: TvBufferWindowOrigin,
    /** The reserve this window was built for, after any budget scaling. */
    val reserveSeconds: Double,
    /** The reserve was held by hysteresis (client-side, or by the server's own commitment). */
    val held: Boolean = false,
    /** A byte budget cut the requested reserve down. */
    val clampedToBudget: Boolean = false,
    val profileId: String = "",
    /**
     * The source allows this reserve to revise a player that is already running.
     *
     * `DefaultLoadControl` freezes its durations at build time, so a reserve that arrives mid-film
     * is inert unless something reads it again while the loader asks. This flag is that
     * permission, and it is off unless the app deliberately asks for the live path — a window
     * built from a profile the viewer chose must keep behaving exactly as it did.
     */
    val liveReserveAllowed: Boolean = false
) {
    /**
     * Identifier reported as `buffer_profile` in the playback-quality summary.
     *
     * The manual path keeps sending the bare profile name it has always sent, so enabling the
     * adaptive policy cannot silently change the meaning of existing backend statistics.
     */
    val telemetryId: String
        get() {
            if (origin == TvBufferWindowOrigin.MANUAL) return profileId
            return buildString {
                append(TELEMETRY_ADVICE_PREFIX).append(profileId)
                if (held) append("+h")
                if (clampedToBudget) append("+c")
            }.take(MAX_TELEMETRY_ID_LENGTH)
        }

    /** Enforces the builder's ordering chain without raising the thresholds a viewer waits for. */
    fun normalized(): TvBufferWindow {
        val start = playbackStartMs.coerceAtLeast(MIN_PLAYABLE_THRESHOLD_MS)
        val rebuffer = rebufferMs.coerceAtLeast(start)
        val min = minBufferMs.coerceAtLeast(rebuffer)
        val max = maxBufferMs.coerceAtLeast(min)
        val back = backBufferMs.coerceIn(0, max)
        return copy(
            playbackStartMs = start,
            rebufferMs = rebuffer,
            minBufferMs = min,
            maxBufferMs = max,
            backBufferMs = back,
            reserveSeconds = min / 1000.0
        )
    }

    /**
     * True when `DefaultLoadControl.Builder` would accept this window.
     *
     * The builder asserts `minBufferMs >= bufferForPlaybackMs`, `minBufferMs >=
     * bufferForPlaybackAfterRebufferMs`, `maxBufferMs >= minBufferMs` and non-negativity, and it
     * throws while building — so a caller that passed an unvalidated window would lose playback
     * rather than only lose the adaptive benefit.
     */
    fun isAcceptedByLoadControl(): Boolean = playbackStartMs >= 0 && rebufferMs >= 0 &&
        minBufferMs >= playbackStartMs && minBufferMs >= rebufferMs &&
        maxBufferMs >= minBufferMs && backBufferMs >= 0

    /** Material the player tries to keep ahead, in bytes, or null when the rate is unknown. */
    fun reserveBytesAt(bitrateBps: Long?): Long? = bytesForMillis(minBufferMs, bitrateBps)

    /** Material one loading burst may reach, in bytes, or null when the rate is unknown. */
    fun burstBytesAt(bitrateBps: Long?): Long? = bytesForMillis(maxBufferMs, bitrateBps)

    companion object {
        /** Longest `buffer_profile` the backend accepts; the field is trimmed to 32 there. */
        const val MAX_TELEMETRY_ID_LENGTH: Int = 32
        const val MIN_PLAYABLE_THRESHOLD_MS: Int = 1_000
        private const val TELEMETRY_ADVICE_PREFIX = "adv:"

        /** The window the viewer asked for, unchanged, and the shape of today's telemetry. */
        fun manual(profile: BufferProfile): TvBufferWindow = TvBufferWindow(
            minBufferMs = profile.minBufferMs,
            maxBufferMs = profile.maxBufferMs,
            playbackStartMs = profile.playbackStartMs,
            rebufferMs = profile.rebufferMs,
            backBufferMs = profile.backBufferMs,
            origin = TvBufferWindowOrigin.MANUAL,
            reserveSeconds = profile.minBufferMs / 1000.0,
            profileId = profile.name.lowercase()
        )
    }
}

/**
 * Seconds [bytes] covers at [bitrateBps].
 *
 * Null in, null out: an unknown bitrate is not a fast stream, and pretending otherwise would
 * turn a missing measurement into a buffering decision.
 */
internal fun budgetSeconds(bytes: Long?, bitrateBps: Long?): Double? {
    if (bytes == null || bitrateBps == null || bytes <= 0L || bitrateBps <= 0L) return null
    return bytes.toDouble() * 8.0 / bitrateBps.toDouble()
}

internal fun bytesForMillis(millis: Int, bitrateBps: Long?): Long? {
    if (bitrateBps == null || bitrateBps <= 0L || millis <= 0) return null
    val ms = millis.toLong()
    // `bitrate` is a server-supplied Long guarded only by `> 0` (VideoVariants.toDomain), so a
    // sentinel or a lie can overflow `ms * bitrateBps` into a *positive* wrapped value that the
    // live path's `allocatedBytes < byteCost` heap guard would read as affordable. A rate whose
    // byte cost does not fit the type is priced as unknown instead, the same branch an absent
    // bitrate takes, so the guard closes rather than reopening under overflow.
    if (bitrateBps > Long.MAX_VALUE / ms) return null
    return ms * bitrateBps / 8_000L
}

/**
 * The profile bucket the reserve falls into, using the same cut-offs the server uses when it
 * names `recommended_profile`, so a client label and a server label mean the same thing.
 */
internal fun tvBufferShapeId(advice: PlaybackBufferAdvice): String = when {
    advice.signalsMemoryPressure -> "low_memory"
    advice.profileId != null -> advice.profileId
    advice.targetSeconds >= 30.0 -> "large"
    advice.targetSeconds <= 12.0 -> "fast_start"
    else -> "standard"
}

/** Maps one committed advice sample onto the durations Media3 is built with. */
object TvBufferWindowPolicy {

    private const val MAX_CEILING_MS = 600_000L

    /**
     * Reserve seconds become `minBufferMs`; the burst bound and the resume threshold come from
     * the contract when it states them and from the viewer's profile otherwise.
     *
     * [byteBudgetBytes] and [bitrateBps] are the two halves of one claim — that the material
     * the player will hold fits the heap. Both are needed: without a rate there is no byte
     * cost to measure, and then the policy refuses to go deeper than the profile the viewer
     * picked, which is exposure the app already ships.
     *
     * [liveReserve] stamps the permission to revise a player that is already running onto the
     * window. It changes no duration, so the same advice builds the same player either way.
     */
    fun windowFor(
        advice: PlaybackBufferAdvice,
        manual: BufferProfile,
        byteBudgetBytes: Long?,
        bitrateBps: Long?,
        liveReserve: Boolean = false
    ): TvBufferWindow {
        val manualWindow = TvBufferWindow.manual(manual)
        val requestedReserveMs = (advice.targetSeconds * 1000.0).roundToInt().coerceAtLeast(TvBufferWindow.MIN_PLAYABLE_THRESHOLD_MS)
        val requestedBurstMs = (advice.maxBufferMs ?: manual.maxBufferMs).coerceAtLeast(requestedReserveMs)
        // Floored, and capped at a window no advice can reach: rounding up would let the
        // reserve cost one byte more than the budget, and an absurd budget never bites anyway.
        val ceilingMs = budgetSeconds(byteBudgetBytes, bitrateBps)
            ?.let { (it * 1000.0).toLong().coerceIn(1L, MAX_CEILING_MS) }
            ?.toInt()

        var reserveMs = requestedReserveMs
        var burstMs = requestedBurstMs
        var clamped = false
        if (ceilingMs != null) {
            if (reserveMs > ceilingMs) {
                // Proportional, like the server's own ceiling: shrinking only the burst bound
                // would leave the refill watermark above what the budget can hold.
                val scale = ceilingMs.toDouble() / reserveMs.toDouble()
                reserveMs = ceilingMs
                burstMs = (burstMs * scale).roundToInt()
                clamped = true
            } else if (burstMs > ceilingMs) {
                // The watermark fits but one burst would not: the refill stays, the burst goes.
                burstMs = ceilingMs
                clamped = true
            }
        } else {
            reserveMs = reserveMs.coerceAtMost(manual.maxBufferMs)
            burstMs = burstMs.coerceAtMost(manual.maxBufferMs)
        }

        // A seek or a stall waits for this one, so the advice may lower it but never raise it
        // above the profile the viewer chose.
        val rebufferMs = (advice.rebufferMs ?: manual.rebufferMs).coerceIn(manual.playbackStartMs, manual.rebufferMs)
        return TvBufferWindow(
            minBufferMs = reserveMs,
            maxBufferMs = burstMs,
            playbackStartMs = manualWindow.playbackStartMs,
            rebufferMs = rebufferMs,
            backBufferMs = manualWindow.backBufferMs,
            origin = TvBufferWindowOrigin.ADVICE,
            reserveSeconds = reserveMs / 1000.0,
            held = advice.reserveHeld,
            clampedToBudget = clamped,
            profileId = tvBufferShapeId(advice),
            liveReserveAllowed = liveReserve
        ).normalized()
    }
}
