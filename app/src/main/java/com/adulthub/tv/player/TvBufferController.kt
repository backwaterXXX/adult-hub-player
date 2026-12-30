package com.adulthub.tv.player

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.PlaybackCapabilitiesDto
import com.adulthub.tv.data.api.SessionIdentity
import com.adulthub.tv.data.local.BufferProfile
import com.adulthub.tv.diagnostics.AppLog as Log
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import retrofit2.HttpException

private const val TAG = "TvBuffer"
private const val DEFAULT_REFRESH_TTL_MS = 60_000L
private const val DEFAULT_FRESH_MS = 120_000L
private const val DEFAULT_STALE_LIMIT_MS = 600_000L
private const val DEFAULT_FAILURE_BACKOFF_MS = 300_000L
private const val DEFAULT_UNSUPPORTED_RETRY_MS = 6L * 3_600_000L

/**
 * How long an unbound answer is waited out before asking again.
 *
 * The binding appears when the film's first Range opens a window on the server, which is seconds
 * after a player is prepared, so a short wait is the whole cost of asking a second time instead
 * of sizing this film from somebody else's stream.
 */
private const val DEFAULT_UNBOUND_RETRY_MS = 5_000L

/** One schedule per film and per sign-in, so switching films is not held back by the last one. */
private const val MAX_RETRY_KEYS = 8

/**
 * Answers "which buffering window should this player use?".
 *
 * [windowFor] is called while an `ExoPlayer` is built, and again while one is loading when the
 * source allows a live reserve, so it must stay cheap: it reads a committed decision and never
 * suspends, never fetches and never throws. Returning null means "no advice", and the caller keeps
 * the profile the viewer chose, which is the shipped behaviour.
 */
interface TvBufferWindowSource {
    fun windowFor(manual: BufferProfile, bitrateBps: Long?): TvBufferWindow?

    /**
     * Whether a committed reserve may revise a player that is already running, and not only size the
     * next one.
     *
     * The window a player is built with cannot answer this, because it is frozen at the moment of the
     * build and the first answer that describes this film normally arrives after it. Asking the source
     * is what lets advice that arrives mid-film reach the player that is pulling that film.
     */
    val liveReserveAllowed: Boolean get() = false

    /**
     * A player is about to be built, so advice that arrives now is worth more than advice that
     * arrives after it. Implementations must not block the caller.
     */
    fun kick() = Unit

    /**
     * A source is about to play at [bitrateBps], so the reserve has a byte cost and the advice
     * may be due again. Implementations must not block the caller: the film starts regardless.
     */
    fun noteSourceBitrate(bitrateBps: Long?) = Unit

    /**
     * The player reached ready at [bitrateBps], so this film has bytes in flight under its own
     * session.
     *
     * The backend binds an answer to a stream it has served bytes on, so this is the first moment a
     * question can be answered about the film the viewer is watching rather than the last stream the
     * server saw. Implementations must not block the caller, and may not spend a request every time
     * the event repeats: ready fires again after every rebuffer.
     */
    fun noteStreamReady(bitrateBps: Long?) = Unit

    /**
     * Names the film the next player is for and the session its byte requests carry.
     *
     * [playbackSessionId] has to be the value that goes out as `X-Playback-Session-Id` on this
     * film's Range requests: that header is the only name the backend can bind advice to a
     * session with, and a different value asks about a stream nobody is pulling. A null leaves
     * the name unchanged for the same film and clears it for another one.
     *
     * Implementations must not block the caller and must not fetch here: the film starts either
     * way, and [kick] is what asks.
     */
    fun notePlaybackScope(itemId: String?, playbackSessionId: String?) = Unit

    /**
     * Names the film the player is pulling bytes for, with the header value it sends for it.
     *
     * [notePlaybackScope] can only name the film navigation asked for, and a player that changes
     * film in place leaves that name behind — so for the length of one film the client would size
     * its reserve from the stream the viewer left. This is the same scope named by the only caller
     * that reads the descriptor, and it is the name the backend can have bound the advice to.
     */
    fun noteStreamedScope(itemId: String?, playbackSessionId: String?) = Unit
}

/** The mobile client and any TV build that got no advice use this: the viewer's profile, unchanged. */
object NoTvBufferAdvice : TvBufferWindowSource {
    override fun windowFor(manual: BufferProfile, bitrateBps: Long?): TvBufferWindow? = null
}

/** What one refresh attempt did; the cooldown paths are outcomes too, because tests assert them. */
enum class TvBufferRefresh {
    COMMITTED,

    /** The film or the stream moved while the answer was in flight, so it describes neither. */
    SUPERSEDED,
    SKIPPED_NO_SESSION,
    SKIPPED_COOLDOWN,
    SKIPPED_IN_FLIGHT,
    ADVICE_ABSENT,
    ADVICE_UNBOUND,
    PAYLOAD_REJECTED,
    ENDPOINT_UNSUPPORTED,
    UNAUTHORIZED,
    NETWORK_FAILED,
    NO_CLIENT
}

/** The committed decision, for the diagnostics screen and the tests. */
data class TvBufferAdviceSnapshot(
    val committedSeconds: Double,
    val reason: String?,
    val held: Boolean,
    val ageMs: Long,
    val fresh: Boolean,
    val transitions: Int,
    val lastOutcome: TvBufferRefresh?,
    /** The film this reserve was committed for, and whether the backend bound it at all. */
    val itemId: String? = null,
    val bound: Boolean? = null
)

/**
 * An answer, or the outcome of not getting one. A failure carries the cooldown it earned, so the
 * caller cannot forget that a missing endpoint and a dropped packet are different waits.
 */
private sealed interface CapabilitiesReadout {
    data class Answered(val dto: PlaybackCapabilitiesDto) : CapabilitiesReadout
    data class Failed(val outcome: TvBufferRefresh) : CapabilitiesReadout
}

/**
 * Reads `GET /api/v1/playback/capabilities` and turns it into one committed reserve.
 *
 * The endpoint takes no query parameter (the backend answers any with HTTP 400), so what this
 * client says about the film travels in a header: the playback session [notePlaybackScope] was
 * given is sent as `X-Playback-Session-Id`, and from backend 0.8.25 that is what the answer is
 * bound to — the film that session has bytes in, declared by `advice_bound` and `advice_item_id`.
 * Two commitments therefore have to be honoured here, and both are device-level because
 * `DefaultLoadControl` has no other unit: advice collected for one sign-in must not set the
 * buffering of the next, and advice measured on one film must not size the reserve of another.
 * A film change therefore retires the committed reserve instead of carrying it over, and an
 * answer the backend refuses to bind is refused rather than applied to the wrong film.
 *
 * Timing rules, all of them enforced by an injected [clock] rather than by waiting:
 *
 * * the request never gates playback. [kick] is fire-and-forget, single-flight, and returns
 *   without touching the network when a session is missing or the answer is still inside its
 *   [refreshTtlMs];
 * * an answer younger than [freshMs] is live advice;
 * * an answer older than that but younger than [staleLimitMs] still builds players — the reserve
 *   a device is already running with is a measured state, and throwing it away at the first
 *   network error would trade a working buffer for the shipped default;
 * * past [staleLimitMs] the commitment is dropped and the viewer's profile returns;
 * * a server that has no advice at all, or that answers 404/405, is asked again in hours rather
 *   than minutes, and a plain failure in [failureBackoffMs];
 * * an answer that lands after the film or the session it was asked for has been replaced is
 *   dropped instead of committed, because the stream it measured is no longer the one playing.
 *
 * A new answer is filtered through [hysteresis] before it is stored, so the reserve a player is
 * built with is the committed one rather than the instantaneous one.
 */
class TvBufferController(
    private val apiProvider: () -> AdultHubApi?,
    private val sessionProvider: () -> SessionIdentity?,
    private val scope: CoroutineScope,
    private val byteBudgetProvider: () -> Long? = { null },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val hysteresis: TvBufferHysteresis = TvBufferHysteresis(clock = clock),
    private val refreshTtlMs: Long = DEFAULT_REFRESH_TTL_MS,
    private val freshMs: Long = DEFAULT_FRESH_MS,
    private val staleLimitMs: Long = DEFAULT_STALE_LIMIT_MS,
    private val failureBackoffMs: Long = DEFAULT_FAILURE_BACKOFF_MS,
    private val unsupportedRetryMs: Long = DEFAULT_UNSUPPORTED_RETRY_MS,
    private val unboundRetryMs: Long = DEFAULT_UNBOUND_RETRY_MS,
    /**
     * Whether a committed reserve may also revise a player that is already running, instead of
     * sizing only the next one. Off by default: the live path is the half of this feature that
     * touches a film the viewer is watching, and a deeper reserve has to be seen to hold on a box
     * before it is asked for mid-film.
     */
    private val liveReserveEnabled: Boolean = false
) : TvBufferWindowSource {

    /**
     * What the next player is for: the film on screen and the session its bytes arrive under.
     *
     * [fromPlayer] separates a name the player read off its own descriptor from a name navigation
     * still holds, which is the difference between the film being pulled and the film that was
     * asked for.
     */
    private data class PlaybackScope(
        val itemId: String?,
        val sessionId: String?,
        val fromPlayer: Boolean = false
    )

    private data class Entry(
        val identity: SessionIdentity,
        val advice: PlaybackBufferAdvice,
        val readAtMs: Long,
        val itemId: String?,
        val sessionId: String?
    )

    private val fetching = AtomicBoolean(false)
    private val committedLock = Any()
    private val crashGuard = CoroutineExceptionHandler { _, error ->
        Log.w(TAG, "buffer advice attempt stopped (${error.javaClass.simpleName})")
    }

    @Volatile
    private var entry: Entry? = null

    private val retryLock = Any()

    /**
     * When the next request is allowed, per sign-in: a success pushes it by the ttl, a failure by
     * the backoff. One account's cooldown must not hold the advice of the next account hostage,
     * and a box signs in to a handful of accounts at most, so the map stays tiny and evicts by age.
     */
    private val retries = LinkedHashMap<String, Ask>()

    @Volatile
    private var observedBitrateBps: Long? = null

    @Volatile
    private var playbackScope: PlaybackScope? = null

    @Volatile
    private var lastOutcome: TvBufferRefresh? = null

    /**
     * The schedule of one session: whether a request is due yet, whether that server said it has no
     * advice at all, and whether this film has an ask of its own still owed to it.
     */
    private class Ask(
        var allowedAtMs: Long = 0L,
        var endpointSilent: Boolean = false,
        /** The film reached ready and the ask that sighting earned has not gone out yet. */
        var awaitingReadyAsk: Boolean = false,
        /** Whether this film has already been given the one ask its own bytes bought. */
        var readyAskSpent: Boolean = false
    )

    private fun askFor(key: String): Ask = synchronized(retryLock) {
        retries.getOrPut(key) {
            Ask().also {
                retries[key] = it
                while (retries.size > MAX_RETRY_KEYS) retries.remove(retries.keys.first())
            }
        }
    }

    private fun defer(key: String, allowedAt: Long, silent: Boolean) {
        synchronized(retryLock) {
            val ask = askFor(key)
            ask.allowedAtMs = allowedAt
            ask.endpointSilent = silent
        }
    }

    override fun noteSourceBitrate(bitrateBps: Long?) {
        rememberBitrate(bitrateBps)
        // The rate is what turns the reserve into bytes, and a new source is the moment the
        // server's own advice can change. The ask is queued and the caller returns on its own:
        // the film starts now either way.
        kick()
    }

    override fun noteStreamReady(bitrateBps: Long?) {
        rememberBitrate(bitrateBps)
        if (armReadyAsk()) kick()
    }

    private fun rememberBitrate(bitrateBps: Long?) {
        observedBitrateBps = bitrateBps?.takeIf { it > 0L && it < Long.MAX_VALUE / 4L }
    }

    /**
     * The schedule a ready sighting speaks for: this sign-in, the film being pulled, no commitment yet.
     */
    private fun readyAskKey(): String? {
        if (!liveReserveEnabled) return null
        val identity = sessionProvider() ?: return null
        if (entry?.identity == identity) return null
        return keyFor(identity, playbackScope?.itemId)
    }

    /**
     * Books the one ask this film earns by having bytes in flight, and says whether it is still owed.
     *
     * Reaching ready repeats on every rebuffer, and a repeating event may not spend a request each
     * time, so a film buys this ask once and never again; a film that already has advice does not
     * need it at all.
     */
    private fun armReadyAsk(): Boolean {
        val key = readyAskKey() ?: return false
        return synchronized(retryLock) {
            val ask = askFor(key)
            if (ask.awaitingReadyAsk || ask.readyAskSpent) false
            else {
                ask.awaitingReadyAsk = true
                true
            }
        }
    }

    /**
     * Takes the booked ask for the request that is about to leave. Claimed only by a request that won
     * the single-flight guard, so an ask already in flight when the film reached ready cannot spend
     * the sighting it was sent before.
     */
    private fun claimReadyAsk(): Boolean {
        val key = readyAskKey() ?: return false
        return synchronized(retryLock) {
            val ask = askFor(key)
            if (!ask.awaitingReadyAsk) false
            else {
                ask.awaitingReadyAsk = false
                ask.readyAskSpent = true
                true
            }
        }
    }

    /** Whether a booked ask is still sitting unclaimed, so the caller may try to send it again. */
    private fun readyAskOwed(): Boolean {
        val key = readyAskKey() ?: return false
        return synchronized(retryLock) { askFor(key).awaitingReadyAsk }
    }

    override fun notePlaybackScope(itemId: String?, playbackSessionId: String?) {
        val previous = playbackScope
        val sameFilm = previous?.itemId == itemId
        // A name that arrived earlier for the same film is kept across a note that carries none:
        // the screen knows the film before the descriptor resolves, and losing the session here
        // would ask the backend about a stream this player will not be pulling.
        val sessionId = playbackSessionId ?: previous?.sessionId.takeIf { sameFilm }
        val streamed = previous?.takeIf { it.fromPlayer && it.itemId != itemId && it.sessionId == sessionId }
        if (streamed != null && sessionId != null) {
            // The player has already named this exact stream, so the route's name is the lagging
            // half of the pair and not a film change. Keep the name the bytes are pulled under.
            playbackScope = streamed.copy(sessionId = sessionId)
            return
        }
        if (sameFilm && sessionId == previous?.sessionId) return
        playbackScope = PlaybackScope(itemId, sessionId)
        val current = entry
        if (current != null && current.itemId != itemId) {
            // Retired at the moment the film changes and not at the next player build, because by
            // then the wrong reserve would already have been written into a LoadControl.
            drop(current)
        }
    }

    override fun noteStreamedScope(itemId: String?, playbackSessionId: String?) {
        val previous = playbackScope
        val sessionId = playbackSessionId ?: previous?.sessionId.takeIf { previous?.itemId == itemId }
        val alreadyNamed = previous != null && previous.fromPlayer && previous.itemId == itemId &&
            previous.sessionId == sessionId
        if (alreadyNamed) return
        playbackScope = PlaybackScope(itemId, sessionId, fromPlayer = true)
        val current = entry
        // A committed answer the player attributes to the very session it was measured on belongs
        // to this film, whatever the route still calls it. The label follows the stream, because a
        // stale label would retire advice the backend had just bound to this film's bytes. A sample
        // of any other stream is retired here rather than at the next player build, because by then
        // the wrong reserve would already have been written into a LoadControl.
        if (current != null && current.itemId != itemId) {
            if (sessionId != null && current.sessionId == sessionId) {
                synchronized(committedLock) {
                    if (entry === current) entry = current.copy(itemId = itemId)
                }
            } else {
                drop(current)
            }
        }
    }

    override val liveReserveAllowed: Boolean get() = liveReserveEnabled

    override fun windowFor(manual: BufferProfile, bitrateBps: Long?): TvBufferWindow? {
        val current = entry ?: return null
        return when {
            isTrusted(current) -> TvBufferWindowPolicy.windowFor(
                advice = current.advice,
                manual = manual,
                byteBudgetBytes = byteBudgetProvider(),
                bitrateBps = bitrateBps ?: observedBitrateBps,
                liveReserve = liveReserveEnabled
            )

            else -> {
                drop(current)
                null
            }
        }
    }

    /**
     * Advice is only this viewer's while all three of its owners still hold: the sign-in it was
     * collected under, the age it is still live enough for, and the film it was measured on.
     *
     * The film may be named two ways. A route names the film it asked for, and then only a matching
     * name keeps the commitment; a player names the film it is pulling bytes for, and then the
     * stream itself is the evidence — the backend bound that answer to that session, so a route
     * still holding the previous film's name says nothing about which film is playing.
     */
    private fun isTrusted(current: Entry): Boolean {
        val scope = playbackScope
        val namedThisFilm = current.itemId == scope?.itemId
        val streamedOnThisSession = scope?.fromPlayer == true && current.sessionId != null &&
            current.sessionId == scope.sessionId
        return current.identity == sessionProvider() && clock() - current.readAtMs <= staleLimitMs &&
            (namedThisFilm || streamedOnThisSession)
    }

    /** Asks for advice if that is due, without waiting for the answer and without blocking. */
    override fun kick() {
        if (fetching.get()) return
        if (!due(clock(), sessionProvider())) return
        // Advice is a nice-to-have, so nothing this coroutine does may reach the thread that
        // started playback: an unexpected failure ends the attempt and leaves the profile.
        scope.launch(ioDispatcher + crashGuard) { refreshNow() }
    }

    /**
     * Whether a request is worth sending now.
     *
     * The schedule belongs to the sign-in, so a new account asks for its own advice instead of
     * inheriting the cooldown of the one that played before it. A commitment that grew stale while
     * the endpoint was failing is worth another ask, so the viewer does not hold on to a reserve
     * that was already minutes old for the length of a backoff; an endpoint that answered "no
     * advice" is not, because asking again says the same thing.
     */
    private fun due(now: Long, identity: SessionIdentity?, proven: Boolean = false): Boolean {
        if (identity == null) return false
        val current = entry?.takeIf { it.identity == identity }
        // The film the answer belongs to keeps its own schedule, so a commitment is refreshed on
        // its own clock and a new film can ask its own question at once.
        return isDue(keyFor(identity, current?.itemId ?: playbackScope?.itemId), now, current, proven)
    }

    private fun isDue(key: String, now: Long, current: Entry?, proven: Boolean): Boolean = synchronized(retryLock) {
        val ask = askFor(key)
        // The ask a film earns by having bytes in flight is not held back by the wait its own earlier,
        // unanswerable question brought on. That wait is five seconds precisely because a binding
        // appears seconds after a player is prepared, and a healthy box reaches ready inside it — so
        // without this the one question the backend *can* answer arrives during a cooldown that the
        // question nobody could answer is responsible for.
        proven || (ask.awaitingReadyAsk && current == null) || now >= ask.allowedAtMs ||
            (current != null && now - current.readAtMs > freshMs && !ask.endpointSilent)
    }

    /**
     * The request itself, exposed so a test can drive it on a controlled clock instead of
     * racing the [scope]. Production callers use [kick].
     */
    suspend fun refreshNow(): TvBufferRefresh {
        if (!fetching.compareAndSet(false, true)) return TvBufferRefresh.SKIPPED_IN_FLIGHT
        val proven = claimReadyAsk()
        return try {
            attempt(proven)
        } finally {
            fetching.set(false)
            // A booked ask that the single-flight guard turned away is not answered, only delayed: it
            // goes out now that the request which held the guard has landed. One ask per film is the
            // whole budget, and this takes it once, so it cannot repeat.
            if (readyAskOwed()) kick()
        }
    }

    private suspend fun attempt(proven: Boolean): TvBufferRefresh {
        val identity = sessionProvider()
        val now = clock()
        val outcome = when {
            identity == null -> TvBufferRefresh.SKIPPED_NO_SESSION
            !due(now, identity, proven) -> TvBufferRefresh.SKIPPED_COOLDOWN
            else -> fetch(identity, now)
        }
        lastOutcome = outcome
        return outcome
    }

    /** Drops the advice and the committed reserve, e.g. when the account signs out. */
    fun clear() {
        val current = entry
        entry = null
        synchronized(retryLock) { retries.clear() }
        if (current != null) forgetCommitted(current.identity, current.itemId)
    }

    fun snapshot(): TvBufferAdviceSnapshot? {
        val current = entry ?: return null
        val age = clock() - current.readAtMs
        return if (isTrusted(current)) {
            TvBufferAdviceSnapshot(
                committedSeconds = current.advice.targetSeconds,
                reason = current.advice.reason,
                held = current.advice.reserveHeld,
                ageMs = age,
                fresh = age <= freshMs,
                transitions = current.advice.transitions ?: 0,
                lastOutcome = lastOutcome,
                itemId = current.itemId,
                bound = current.advice.bound
            )
        } else {
            null
        }
    }

    private suspend fun fetch(identity: SessionIdentity, now: Long): TvBufferRefresh {
        val scope = playbackScope
        val key = keyFor(identity, scope?.itemId)
        val api = apiProvider() ?: return deferred(TvBufferRefresh.NO_CLIENT, now, key)
        return when (val readout = capabilities(api, now, key, scope?.sessionId)) {
            is CapabilitiesReadout.Failed -> readout.outcome
            is CapabilitiesReadout.Answered -> accept(identity, key, readout.dto, now, scope)
        }
    }

    private suspend fun capabilities(
        api: AdultHubApi,
        now: Long,
        key: String,
        playbackSessionId: String?
    ): CapabilitiesReadout = try {
        CapabilitiesReadout.Answered(api.getPlaybackCapabilities(playbackSessionId))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: HttpException) {
        CapabilitiesReadout.Failed(refused(error, now, key))
    } catch (error: IOException) {
        Log.d(TAG, "capabilities unreachable (${error.javaClass.simpleName})")
        CapabilitiesReadout.Failed(deferred(TvBufferRefresh.NETWORK_FAILED, now, key))
    } catch (error: SerializationException) {
        Log.w(TAG, "capabilities payload unreadable (${error.javaClass.simpleName})")
        CapabilitiesReadout.Failed(deferred(TvBufferRefresh.PAYLOAD_REJECTED, now, key))
    }

    /** Which failure this is decides how long the endpoint is left alone. */
    private fun refused(error: HttpException, now: Long, key: String): TvBufferRefresh = when (error.code()) {
        404, 405 -> {
            Log.d(TAG, "no capabilities endpoint (${error.code()})")
            deferred(TvBufferRefresh.ENDPOINT_UNSUPPORTED, now, key, unsupportedRetryMs)
        }

        401, 403 -> {
            // The session is gone; its advice must not outlive it.
            Log.d(TAG, "session rejected by capabilities (${error.code()})")
            clear()
            deferred(TvBufferRefresh.UNAUTHORIZED, now, key)
        }

        else -> {
            // A 400 from this route means the request itself was refused, which is the
            // server's answer and not a transport problem.
            Log.w(TAG, "capabilities refused (${error.code()})")
            deferred(TvBufferRefresh.NETWORK_FAILED, now, key)
        }
    }

    private fun accept(
        identity: SessionIdentity,
        key: String,
        dto: PlaybackCapabilitiesDto,
        now: Long,
        scope: PlaybackScope?
    ): TvBufferRefresh = when (val reading = PlaybackBufferAdviceReader.read(dto)) {
        is BufferAdviceReading.Rejected -> {
            val absent = reading.reason == ADVICE_ABSENT_REASON
            deferred(
                outcome = if (absent) TvBufferRefresh.ADVICE_ABSENT else TvBufferRefresh.PAYLOAD_REJECTED,
                now = now,
                key = key,
                delayMs = if (absent) unsupportedRetryMs else failureBackoffMs
            )
        }

        // The backend said in so many words that these numbers are not this session's film.
        // Sizing a reserve from another viewer's stream is the defect itself, so the answer is
        // refused and the same question asked again once this player has bytes in flight.
        is BufferAdviceReading.Accepted -> when {
            reading.advice.bound == false -> deferred(
                outcome = TvBufferRefresh.ADVICE_UNBOUND,
                now = now,
                key = key,
                delayMs = unboundRetryMs
            )

            else -> commitAdvice(identity, key, reading.advice, now, scope)
        }
    }

    private fun commitAdvice(
        identity: SessionIdentity,
        key: String,
        advice: PlaybackBufferAdvice,
        now: Long,
        scope: PlaybackScope?
    ): TvBufferRefresh {
        // The ask carries the scope read before the round trip, and a round trip is long enough for
        // the player to move: random-next, a restart after an error, or a route that resolved its
        // descriptor late all leave the film being pulled under another session than the one asked
        // about. Such an answer measures a stream nobody is pulling any more, and writing it here
        // would do two kinds of damage at once — it would size the current film from the previous
        // session's bytes, and it would replace the commitment the current film is entitled to earn.
        // So it is dropped whole: no dwell spent on a discarded sample, no entry, no cooldown moved
        // for the film that is playing. `fromPlayer` is deliberately not compared: it says who named
        // the scope, not which stream the numbers describe.
        val current = playbackScope
        if (scope?.itemId != current?.itemId || scope?.sessionId != current?.sessionId) {
            Log.d(TAG, "buffer advice dropped: the stream it was asked for has been replaced")
            return TvBufferRefresh.SUPERSEDED
        }
        val bitrate = observedBitrateBps
        // The same ceiling the window is built with, applied to the sample before it is filtered:
        // a reserve the heap cannot hold is clamped here, so a dwell can never be spent waiting
        // for a target the budget already refused.
        val ceilingSeconds = budgetSeconds(byteBudgetProvider(), bitrate)
        val commitment = synchronized(committedLock) {
            hysteresis.commit(
                key = key,
                targetSeconds = advice.targetSeconds,
                reason = advice.reason ?: advice.profileId,
                forced = advice.signalsMemoryPressure,
                ceilingSeconds = ceilingSeconds
            )
        }
        entry = Entry(
            identity = identity,
            advice = advice.copy(
                targetSeconds = commitment.targetSeconds,
                reason = commitment.telemetryReason,
                reserveHeld = advice.reserveHeld || commitment.held,
                desiredSeconds = advice.desiredSeconds ?: advice.targetSeconds,
                transitions = commitment.transitions
            ),
            readAtMs = now,
            itemId = scope?.itemId,
            sessionId = scope?.sessionId
        )
        defer(key, now + refreshTtlMs, silent = false)
        return TvBufferRefresh.COMMITTED
    }

    /**
     * A failed ask keeps whatever commitment is still alive and moves the next ask out. The
     * reserve a device is running with is a measured state; dropping it at the first dropped
     * packet would trade a working buffer for the shipped default.
     */
    private fun deferred(
        outcome: TvBufferRefresh,
        now: Long,
        key: String,
        delayMs: Long = failureBackoffMs
    ): TvBufferRefresh {
        defer(
            key = key,
            allowedAt = now + delayMs,
            silent = outcome == TvBufferRefresh.ADVICE_ABSENT || outcome == TvBufferRefresh.ENDPOINT_UNSUPPORTED
        )
        return outcome
    }

    /** Retires one surviving commitment: the reserve it was built from is no longer trusted. */
    private fun drop(current: Entry) {
        val removed = synchronized(committedLock) {
            if (entry !== current) false else true.also { entry = null }
        }
        // A newer commitment under the same key belongs to a live answer, so it keeps its reserve.
        if (removed) forgetCommitted(current.identity, current.itemId)
    }

    private fun forgetCommitted(identity: SessionIdentity, itemId: String?) {
        synchronized(committedLock) { hysteresis.forget(keyFor(identity, itemId)) }
    }

    /**
     * The schedule and the dwell belong to the film and not only to the sign-in: the reserve held
     * for one title says nothing about the link evidence of the next, and a film change has to be
     * able to ask its own question instead of waiting out the ttl of the one it left.
     */
    private fun keyFor(identity: SessionIdentity, itemId: String?): String {
        val base = "${identity.serverUrl}|${identity.userId}|${identity.generation}"
        return if (itemId == null) base else "$base|$itemId"
    }

    private companion object {
        const val ADVICE_ABSENT_REASON = "no_adaptive_buffering"
    }
}
