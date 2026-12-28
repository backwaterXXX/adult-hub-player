package com.adulthub.tv.player

import kotlin.math.abs
import kotlin.math.floor

/** What [TvBufferHysteresis.commit] decided about one sample. */
enum class TvReserveOutcome { PRIMED, MOVED, HELD, DISABLED }

/** The reserve the client plays with after one sample was filtered. */
data class TvReserveCommitment(
    val targetSeconds: Double,
    val outcome: TvReserveOutcome,
    val reason: String?,
    val transitions: Int
) {
    /** The sample was not applied; the previously committed reserve is still in use. */
    val held: Boolean get() = outcome == TvReserveOutcome.HELD

    /** The committed reserve changed with this sample. */
    val applied: Boolean get() = outcome == TvReserveOutcome.PRIMED || outcome == TvReserveOutcome.MOVED

    /** Mirrors the suffix the server appends to `reason`, so both logs read alike. */
    val telemetryReason: String get() = if (held) "${reason ?: "held"}+held" else reason ?: "unknown"
}

private const val DEFAULT_RETIRE_DWELL_MS = 15_000L
private const val DEFAULT_DEAD_BAND_SECONDS = 2.0
private const val DEFAULT_DEAD_BAND_RATIO = 0.10
private const val MAX_DEAD_BAND_RATIO = 0.9
private const val SECOND_RESOLUTION = 10.0

/**
 * Stickiness for the committed playback reserve — the client mirror of the backend's
 * `resolver/buffer_hysteresis.py`.
 *
 * The advice endpoint is a pure function of instantaneous signals, so on a jittery link it
 * flips the target at the sampling cadence. The two errors are not equal: an under-provisioned
 * reserve costs the viewer a stall, an over-provisioned one costs only bytes, so
 *
 * * deepening is filtered by a dead band and nothing else — no dwell;
 * * retiring needs the same shallower target seen twice *and* [retireDwellMs] of dwell;
 * * memory pressure and a byte ceiling force both directions at once, because holding a deep
 *   reserve the budget just rejected would keep bytes the device has been told to give back.
 *
 * [ceilingSeconds] is applied to the sample before it is filtered, exactly as the backend's
 * `_clamp_to_ceiling` does, so a target the heap cannot hold is never committed even for the
 * length of a dwell.
 *
 * The backend commits blocks of a read loop it owns; this client commits seconds, which is all
 * `DefaultLoadControl` exposes. Everything else — the rounding to a tenth of a second, the
 * asymmetric band, the two-sample confirmation, the dwell measured from the last move, the
 * `reason+held` suffix, the bounded key set and the kill switch — is the same rule, so a
 * reserve the server reports as held is held here for the same reason.
 *
 * [clock] is injected: the dwell and the dead band are the whole behaviour, and a test that
 * waits in real time to prove them is a test that fails on a loaded machine.
 */
class TvBufferHysteresis(
    private val clock: () -> Long = { System.currentTimeMillis() },
    // Off by default, the way `PLAYBACK_BUFFER_HYSTERESIS_ENABLED` is off on the server: the
    // advice itself ships switched on, the stickiness layered on top of it is the experiment.
    private val enabled: Boolean = false,
    private val retireDwellMs: Long = DEFAULT_RETIRE_DWELL_MS,
    private val deadBandSeconds: Double = DEFAULT_DEAD_BAND_SECONDS,
    private val deadBandRatio: Double = DEFAULT_DEAD_BAND_RATIO,
    private val maxKeys: Int = 1
) {
    private class State(
        var seconds: Double,
        var reason: String?,
        var changedAt: Long,
        var pendingSeconds: Double? = null,
        var transitions: Int = 0,
        var holds: Int = 0
    )

    private val byKey = LinkedHashMap<String, State>()
    private val dwellMs = if (retireDwellMs < 0L) DEFAULT_RETIRE_DWELL_MS else retireDwellMs
    private val band = if (deadBandSeconds < 0.0) DEFAULT_DEAD_BAND_SECONDS else deadBandSeconds
    private val ratio = deadBandRatio.coerceIn(0.0, MAX_DEAD_BAND_RATIO)
    private val capacity = maxKeys.coerceAtLeast(1)

    /** Filters [targetSeconds] against the committed reserve for [key]. */
    fun commit(
        key: String,
        targetSeconds: Double,
        reason: String? = null,
        forced: Boolean = false,
        ceilingSeconds: Double? = null
    ): TvReserveCommitment {
        val stamp = clock()
        if (targetSeconds <= 0.0 || !targetSeconds.isFinite()) {
            forget(key)
            return TvReserveCommitment(0.0, TvReserveOutcome.DISABLED, reason ?: "disabled", 0)
        }
        val ceiling = ceilingSeconds?.takeIf { it.isFinite() && it > 0.0 }
        val clamped = ceiling != null && targetSeconds > ceiling
        return filter(key, wantedSeconds(targetSeconds, ceiling, clamped), reason, forced, stamp, clamped)
    }

    /**
     * Never promise a reserve the budget cannot hold, and never promise the seconds that no
     * longer fit into it: the ceiling shrinks the sample before it is filtered, and it is
     * rounded down so that rounding up cannot exceed the bound.
     */
    private fun wantedSeconds(targetSeconds: Double, ceiling: Double?, clamped: Boolean): Double {
        val bounded = if (clamped) ceiling ?: targetSeconds else targetSeconds
        val rounded = bounded.roundToOneDecimal()
        return if (clamped && ceiling != null && rounded > ceiling) ceiling else rounded
    }

    private fun filter(
        key: String,
        wanted: Double,
        reason: String?,
        forced: Boolean,
        stamp: Long,
        clampedToCeiling: Boolean
    ): TvReserveCommitment {
        val state = byKey[key] ?: return prime(key, wanted, reason, stamp)
        return when {
            // Switched off replays the sample; a ceiling that bit shrinks at once in both
            // directions, because dwelling on blocks the budget just rejected keeps bytes the
            // device was told to give back.
            !enabled || (clampedToCeiling && wanted < state.seconds) -> move(state, wanted, reason, stamp)
            wanted == state.seconds || inDeadBand(wanted, state.seconds) -> {
                state.pendingSeconds = null
                hold(state, reason)
            }

            // Deepening costs bytes only, so the dead band is the whole filter.
            wanted > state.seconds -> move(state, wanted, reason, stamp)
            else -> retire(state, wanted, reason, forced, stamp)
        }
    }

    /** Committed reserve for [key] without touching the state machine. */
    fun peek(key: String): Double? = byKey[key]?.seconds

    /** Committed reserve and when it last moved, for the diagnostics screen and the tests. */
    fun peekCommitment(key: String): TvReserveCommitment? = byKey[key]?.let {
        TvReserveCommitment(it.seconds, TvReserveOutcome.HELD, it.reason, it.transitions)
    }

    fun forget(key: String) {
        byKey.remove(key)
    }

    fun clear() {
        byKey.clear()
    }

    /** Total moves across all keys — the number a test checks to catch a flapping reserve. */
    val transitions: Int get() = byKey.values.sumOf { it.transitions }

    /** Total samples that were refused in favour of the committed reserve. */
    val holds: Int get() = byKey.values.sumOf { it.holds }

    /** A shallower target has to be seen twice, and the commitment has to have aged. */
    private fun retire(
        state: State,
        wanted: Double,
        reason: String?,
        forced: Boolean,
        stamp: Long
    ): TvReserveCommitment = when {
        forced -> move(state, wanted, reason, stamp)
        agrees(state, wanted) && stamp - state.changedAt >= dwellMs -> move(state, wanted, reason, stamp)
        else -> hold(state, reason)
    }

    /** Records the shallower target this sample proposes; true when the previous one proposed it too. */
    private fun agrees(state: State, wanted: Double): Boolean = when {
        wanted >= state.seconds -> {
            state.pendingSeconds = null
            false
        }

        state.pendingSeconds == wanted -> true
        else -> {
            state.pendingSeconds = wanted
            false
        }
    }

    private fun inDeadBand(wanted: Double, committed: Double): Boolean =
        abs(wanted - committed) <= maxOf(band, ratio * abs(committed))

    private fun prime(key: String, wanted: Double, reason: String?, stamp: Long): TvReserveCommitment {
        if (byKey.size >= capacity && key !in byKey) byKey.remove(byKey.keys.first())
        byKey[key] = State(seconds = wanted, reason = reason, changedAt = stamp)
        return TvReserveCommitment(wanted, TvReserveOutcome.PRIMED, reason, 0)
    }

    private fun move(state: State, wanted: Double, reason: String?, stamp: Long): TvReserveCommitment {
        state.seconds = wanted
        state.reason = reason
        state.changedAt = stamp
        state.pendingSeconds = null
        state.transitions += 1
        return TvReserveCommitment(wanted, TvReserveOutcome.MOVED, reason, state.transitions)
    }

    private fun hold(state: State, reason: String?): TvReserveCommitment {
        state.holds += 1
        return TvReserveCommitment(state.seconds, TvReserveOutcome.HELD, reason, state.transitions)
    }
}

/**
 * Half-up rounding to one decimal — the resolution the server commits its reserve at, so a
 * sample that only differs in the fourth decimal is the same target and not a transition.
 */
internal fun Double.roundToOneDecimal(): Double = floor(this * SECOND_RESOLUTION + 0.5) / SECOND_RESOLUTION
