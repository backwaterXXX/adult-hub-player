package com.adulthub.tv.player

import com.adulthub.tv.data.api.PlaybackCapabilitiesDto
import com.adulthub.tv.data.local.BufferProfile
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a reserve in seconds costs in the units `DefaultLoadControl` is built with, and what an
 * answer that cannot be trusted must not do.
 *
 * The load control of Media3 1.11 is immutable and its builder throws on an inconsistent
 * window, so the two properties that matter here are the ordering chain and the fact that the
 * thresholds a viewer waits for — the first frame and the resume after a seek — are never taken
 * from the network.
 */
class TvBufferWindowTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val eightMbps = 8_000_000L

    /** 24 MiB at 8 Mbit/s is 25.165 s of material, floored to 25165 ms by the policy. */
    private val twentyFourMebibytes = 24L * 1_048_576L

    private fun advice(
        targetSeconds: Double,
        minBufferMs: Int? = null,
        maxBufferMs: Int? = null,
        rebufferMs: Int? = null,
        profileId: String? = null,
        reason: String? = null,
        memoryPressure: Double? = null,
        reserveHeld: Boolean = false
    ) = PlaybackBufferAdvice(
        targetSeconds = targetSeconds,
        minBufferMs = minBufferMs,
        maxBufferMs = maxBufferMs,
        rebufferMs = rebufferMs,
        profileId = profileId,
        reason = reason,
        memoryPressure = memoryPressure,
        reserveHeld = reserveHeld,
        desiredSeconds = null,
        transitions = null
    )

    private fun window(
        sample: PlaybackBufferAdvice,
        manual: BufferProfile = BufferProfile.STANDARD,
        budget: Long? = null,
        bitrate: Long? = null
    ) = TvBufferWindowPolicy.windowFor(sample, manual, budget, bitrate)

    @Test
    fun `the manual window is the profile the viewer chose and keeps the old telemetry label`() {
        val window = TvBufferWindow.manual(BufferProfile.STANDARD)

        assertEquals(15_000, window.minBufferMs)
        assertEquals(50_000, window.maxBufferMs)
        assertEquals(1_000, window.playbackStartMs)
        assertEquals(3_000, window.rebufferMs)
        assertEquals(30_000, window.backBufferMs)
        assertEquals("standard", window.telemetryId)
        assertEquals(TvBufferWindowOrigin.MANUAL, window.origin)
    }

    @Test
    fun `the first frame and the back buffer stay the viewer's own even on a deep reserve`() {
        val window = window(advice(45.0, maxBufferMs = 60_000, rebufferMs = 3_500))

        // BufferProfile.STANDARD: 1 s to start, 3 s to resume, 30 s of back buffer.
        assertEquals(1_000, window.playbackStartMs)
        assertEquals(30_000, window.backBufferMs)
        assertEquals(3_000, window.rebufferMs)
        assertEquals(45_000, window.minBufferMs)
        assertEquals(TvBufferWindowOrigin.ADVICE, window.origin)
        assertTrue(window.isAcceptedByLoadControl())
    }

    @Test
    fun `without rate evidence the reserve cannot go past the profile the viewer picked`() {
        val window = window(advice(110.0, maxBufferMs = 200_000))

        assertEquals(BufferProfile.STANDARD.maxBufferMs, window.maxBufferMs)
        assertEquals(BufferProfile.STANDARD.maxBufferMs, window.minBufferMs)
        assertFalse(window.clampedToBudget)
        assertTrue(window.isAcceptedByLoadControl())
    }

    @Test
    fun `a byte budget deep in the reserve shrinks the whole window proportionally`() {
        val window = window(advice(45.0, maxBufferMs = 60_000), budget = twentyFourMebibytes, bitrate = eightMbps)

        assertEquals(25_165, window.minBufferMs)
        assertEquals(33_553, window.maxBufferMs)
        assertTrue(window.clampedToBudget)
        // The claim the budget encodes: what the player refills to costs no more than the heap.
        assertEquals(25_165_000L, window.reserveBytesAt(eightMbps))
        assertTrue(window.reserveBytesAt(eightMbps)!! <= twentyFourMebibytes)
        assertTrue(window.isAcceptedByLoadControl())
    }

    @Test
    fun `a budget that only the burst exceeds leaves the refill watermark alone`() {
        val window = window(advice(20.0, maxBufferMs = 60_000), budget = twentyFourMebibytes, bitrate = eightMbps)

        assertEquals(20_000, window.minBufferMs)
        assertEquals(25_165, window.maxBufferMs)
        assertTrue(window.clampedToBudget)
        assertTrue(window.burstBytesAt(eightMbps)!! <= twentyFourMebibytes)
    }

    @Test
    fun `a budget too small for the resume threshold still hands over a window the builder accepts`() {
        val window = window(advice(45.0), budget = 524_288L, bitrate = eightMbps)

        // 512 KiB is half a second at this rate, and Media3 wants `min >= bufferForPlaybackAfter
        // Rebuffer`, so the reserve lands on the resume threshold instead of on a byte claim the
        // player could never fill — still shallower than the 15 s the viewer's profile asks for.
        assertEquals(3_000, window.minBufferMs)
        assertEquals(3_000, window.maxBufferMs)
        assertEquals(3_000, window.rebufferMs)
        assertTrue(window.clampedToBudget)
        assertTrue(window.isAcceptedByLoadControl())
    }

    @Test
    fun `an unknown bitrate is not a fast stream`() {
        val withBudgetOnly = window(advice(45.0), budget = twentyFourMebibytes, bitrate = null)
        val withBitrateOnly = window(advice(45.0), budget = null, bitrate = eightMbps)

        assertFalse(withBudgetOnly.clampedToBudget)
        assertFalse(withBitrateOnly.clampedToBudget)
        assertEquals(45_000, withBudgetOnly.minBufferMs)
        assertEquals(45_000, withBitrateOnly.minBufferMs)
    }

    @Test
    fun `the resume threshold may drop but never rise above the chosen profile`() {
        val lowered = window(advice(30.0, rebufferMs = 1_500))
        val raised = window(advice(30.0, rebufferMs = 9_000))
        val onFastStart = window(advice(30.0, rebufferMs = 200), manual = BufferProfile.FAST_START)

        assertEquals(1_500, lowered.rebufferMs)
        assertEquals(3_000, raised.rebufferMs)
        // FAST_START waits a second for the first frame, so it never waits less than that to
        // resume, and its own 20 s ceiling is the deepest window this viewer asked for.
        assertEquals(1_000, onFastStart.rebufferMs)
        assertEquals(20_000, onFastStart.minBufferMs)
        assertEquals(20_000, onFastStart.maxBufferMs)
    }

    @Test
    fun `a reserve below the resume threshold is lifted to it instead of breaking the chain`() {
        val window = window(advice(0.4))

        assertEquals(3_000, window.minBufferMs)
        assertEquals(3_000, window.rebufferMs)
        assertEquals(3.0, window.reserveSeconds, 1e-9)
        assertTrue(window.isAcceptedByLoadControl())
    }

    @Test
    fun `the shape label follows the server buckets and the memory flag`() {
        assertEquals("large", tvBufferShapeId(advice(45.0)))
        assertEquals("standard", tvBufferShapeId(advice(20.0)))
        assertEquals("fast_start", tvBufferShapeId(advice(8.0)))
        assertEquals("low_memory", tvBufferShapeId(advice(8.0, reason = "memory_pressure")))
        assertEquals("low_memory", tvBufferShapeId(advice(45.0, memoryPressure = 0.91)))
        // A named profile wins, because the server named the bucket it priced the durations for.
        assertEquals("fast_start", tvBufferShapeId(advice(45.0, profileId = "fast_start")))
    }

    @Test
    fun `the telemetry label distinguishes advice and never exceeds the field width`() {
        val held = window(advice(45.0, reserveHeld = true))
        val both = window(advice(45.0, reserveHeld = true), budget = twentyFourMebibytes, bitrate = eightMbps)
        val oversized = TvBufferWindow(
            minBufferMs = 15_000,
            maxBufferMs = 50_000,
            playbackStartMs = 1_000,
            rebufferMs = 3_000,
            backBufferMs = 30_000,
            origin = TvBufferWindowOrigin.ADVICE,
            reserveSeconds = 15.0,
            held = true,
            clampedToBudget = true,
            profileId = "a_profile_name_far_too_long_for_the_report"
        )

        assertEquals("adv:large+h", held.telemetryId)
        assertEquals("adv:large+h+c", both.telemetryId)
        assertEquals(TvBufferWindow.MAX_TELEMETRY_ID_LENGTH, oversized.telemetryId.length)
    }

    @Test
    fun `seconds and bytes convert only when both sides are known`() {
        assertEquals(1.0, budgetSeconds(1_000_000L, 8_000_000L)!!, 1e-9)
        assertNull(budgetSeconds(null, 8_000_000L))
        assertNull(budgetSeconds(1_000_000L, null))
        assertNull(budgetSeconds(0L, 8_000_000L))
        assertNull(budgetSeconds(1_000_000L, 0L))
        assertEquals(1_000_000L, bytesForMillis(1_000, 8_000_000L))
        assertNull(bytesForMillis(1_000, null))
    }

    @Test
    fun `reserve seconds and bytes round-trip through the same rate`() {
        val window = window(advice(30.0, maxBufferMs = 45_000), bitrate = eightMbps)

        // 30 s at 8 Mbps is 30,000,000 bytes, and feeding that cost back must recover the same 30 s.
        assertEquals(30_000_000L, window.reserveBytesAt(eightMbps))
        assertEquals(30.0, budgetSeconds(window.reserveBytesAt(eightMbps), eightMbps)!!, 1e-6)
        // An unknown rate leaves both byte measures unknown rather than inventing a fast stream.
        assertNull(window.reserveBytesAt(null))
        assertNull(window.burstBytesAt(null))
    }

    @Test
    fun `a byte cost the type cannot hold is priced as unknown instead of wrapping`() {
        // A server `bitrate` is only guarded by `> 0`, so a sentinel (Long.MAX_VALUE) or an absurd
        // 2^51 fits the field; both would overflow the product into a *positive* wrapped cost.
        assertNull(bytesForMillis(45_000, Long.MAX_VALUE))
        assertNull(bytesForMillis(45_000, 1L shl 51))
        // Legitimate rates still price, however high, so the guard bites only on overflow.
        assertEquals(15_000_000_000L, bytesForMillis(600_000, 200_000_000L))
        assertEquals(56_250_000_000L, bytesForMillis(45_000, 10_000_000_000L))
        // The exact boundary: the last rate a 45 s burst can hold, and the first one it cannot.
        val fits = Long.MAX_VALUE / 45_000
        assertEquals(45_000L * fits / 8_000L, bytesForMillis(45_000, fits))
        assertNull(bytesForMillis(45_000, fits + 1))
    }

    @Test
    fun `the permission to revise a running player changes no duration and survives normalising`() {
        val frozen = window(advice(45.0, maxBufferMs = 60_000), bitrate = eightMbps)
        val movable = TvBufferWindowPolicy.windowFor(
            advice(45.0, maxBufferMs = 60_000),
            BufferProfile.STANDARD,
            null,
            eightMbps,
            liveReserve = true
        )

        assertTrue(movable.liveReserveAllowed)
        assertFalse(frozen.liveReserveAllowed)
        // The player reads this window again while it is loading, through normalized().
        assertTrue(movable.normalized().liveReserveAllowed)
        assertEquals(frozen.minBufferMs, movable.minBufferMs)
        assertEquals(frozen.maxBufferMs, movable.maxBufferMs)
        assertEquals(frozen.playbackStartMs, movable.playbackStartMs)
    }

    @Test
    fun `every window the policy can build is one the builder accepts`() {
        val targets = listOf(0.5, 1.0, 8.0, 20.0, 45.0, 120.0, 400.0)
        val profiles = BufferProfile.entries
        val budgets = listOf(null, 1L, twentyFourMebibytes, 512_000_000L)
        val bitrates = listOf(null, 400_000L, eightMbps, 60_000_000L)

        for (profile in profiles) {
            for (target in targets) {
                for (budget in budgets) {
                    for (bitrate in bitrates) {
                        val window = window(advice(target, maxBufferMs = 60_000, rebufferMs = 4_000), profile, budget, bitrate)
                        assertTrue("rejected for $profile/$target/$budget/$bitrate", window.isAcceptedByLoadControl())
                        assertTrue(window.minBufferMs >= profile.playbackStartMs)
                        assertEquals(window.playbackStartMs, profile.playbackStartMs)
                        assertTrue(window.rebufferMs <= profile.rebufferMs)
                    }
                }
            }
        }
    }

    private fun dto(raw: String): PlaybackCapabilitiesDto = json.decodeFromString(PlaybackCapabilitiesDto.serializer(), raw)

    @Test
    fun `a missing or unusable answer keeps the viewer's profile`() {
        assertEquals(
            "no_response",
            (PlaybackBufferAdviceReader.read(null) as BufferAdviceReading.Rejected).reason
        )
        assertEquals(
            "no_adaptive_buffering",
            (PlaybackBufferAdviceReader.read(dto("""{"error": "boom"}""")) as BufferAdviceReading.Rejected).reason
        )
        assertEquals(
            "no_target_seconds",
            (PlaybackBufferAdviceReader.read(dto("""{"adaptive_buffering": {"reason": "default"}}""")) as BufferAdviceReading.Rejected).reason
        )
        assertEquals(
            "target_not_positive",
            (PlaybackBufferAdviceReader.read(dto("""{"adaptive_buffering": {"target_buffer_seconds": 0}}""")) as BufferAdviceReading.Rejected).reason
        )
        assertEquals(
            "target_not_positive",
            (PlaybackBufferAdviceReader.read(dto("""{"adaptive_buffering": {"target_buffer_seconds": -3}}""")) as BufferAdviceReading.Rejected).reason
        )
        val staleCeiling = """{"adaptive_buffering": {"target_buffer_seconds": 20, "min_buffer_ms": 40000, "max_buffer_ms": 6000}}"""
        assertEquals(
            "limits_inconsistent",
            (PlaybackBufferAdviceReader.read(dto(staleCeiling)) as BufferAdviceReading.Rejected).reason
        )
    }

    @Test
    fun `an out of range reserve is clamped to what this client builds and is marked as such`() {
        val deep = PlaybackBufferAdviceReader.read(dto("""{"adaptive_buffering": {"target_buffer_seconds": 300}}""")) as BufferAdviceReading.Accepted
        val shallow = PlaybackBufferAdviceReader.read(dto("""{"adaptive_buffering": {"target_buffer_seconds": 0.5}}""")) as BufferAdviceReading.Accepted
        val sound = PlaybackBufferAdviceReader.read(dto("""{"adaptive_buffering": {"target_buffer_seconds": 21.5}}""")) as BufferAdviceReading.Accepted

        assertEquals(120.0, deep.advice.targetSeconds, 1e-9)
        assertTrue(deep.targetWasClamped)
        assertEquals(1.0, shallow.advice.targetSeconds, 1e-9)
        assertTrue(shallow.targetWasClamped)
        assertEquals(21.5, sound.advice.targetSeconds, 1e-9)
        assertFalse(sound.targetWasClamped)
    }

    @Test
    fun `a hold is read from the field or from the reason the older server writes`() {
        val flagged = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 30, "reserve_held": true}}""")
        ) as BufferAdviceReading.Accepted
        val byReason = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 30, "reason": "throughput+held"}}""")
        ) as BufferAdviceReading.Accepted
        val plain = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 30, "reason": "throughput"}}""")
        ) as BufferAdviceReading.Accepted

        assertTrue(flagged.advice.reserveHeld)
        assertTrue(byReason.advice.reserveHeld)
        assertFalse(plain.advice.reserveHeld)
        assertNull(plain.advice.desiredSeconds)
        assertNull(plain.advice.transitions)
    }

    @Test
    fun `only a profile the client knows changes the label`() {
        val known = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 45, "recommended_profile": "large"}}""")
        ) as BufferAdviceReading.Accepted
        val unknown = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 45, "recommended_profile": "4k"}}""")
        ) as BufferAdviceReading.Accepted

        assertEquals("large", known.advice.profileId)
        assertNull(unknown.advice.profileId)
        assertEquals("large", tvBufferShapeId(unknown.advice))
    }

    @Test
    fun `memory pressure is recognised from the profile the reason or the ratio`() {
        val ratio = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 12, "memory_pressure": 0.86}}""")
        ) as BufferAdviceReading.Accepted
        val outOfRange = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 12, "memory_pressure": 1.5}}""")
        ) as BufferAdviceReading.Accepted
        val named = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 12, "recommended_profile": "low_memory"}}""")
        ) as BufferAdviceReading.Accepted

        assertTrue(ratio.advice.signalsMemoryPressure)
        assertFalse(outOfRange.advice.signalsMemoryPressure)
        assertTrue(named.advice.signalsMemoryPressure)
    }

    @Test
    fun `the binding the backend declares is read and an absent one stays unknown`() {
        val bound = PlaybackBufferAdviceReader.read(
            dto(
                """{"adaptive_buffering": {"target_buffer_seconds": 45, "advice_scope": "session",
                 "advice_bound": true, "advice_item_id": "tg:-1001:11:doc"}}"""
            )
        ) as BufferAdviceReading.Accepted
        val unbound = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 45, "advice_bound": false}}""")
        ) as BufferAdviceReading.Accepted
        val silent = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 45}}""")
        ) as BufferAdviceReading.Accepted

        assertEquals(true, bound.advice.bound)
        assertEquals("tg:-1001:11:doc", bound.advice.serverItemId)
        // "not your film" is a value the client acts on, so it must not read as unknown.
        assertEquals(false, unbound.advice.bound)
        assertNull(unbound.advice.serverItemId)
        assertNull(silent.advice.bound)
    }

    @Test
    fun `a binding of the wrong kind is refused rather than reinterpreted`() {
        val misshapen = PlaybackBufferAdviceReader.read(
            dto(
                """{"adaptive_buffering": {"target_buffer_seconds": 45, "advice_bound": "true",
                 "advice_item_id": 42}}"""
            )
        ) as BufferAdviceReading.Accepted
        val oversized = PlaybackBufferAdviceReader.read(
            dto(
                """{"adaptive_buffering": {"target_buffer_seconds": 45, "advice_bound": true,
                 "advice_item_id": "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"}}"""
            )
        ) as BufferAdviceReading.Accepted

        assertNull(misshapen.advice.bound)
        assertNull(misshapen.advice.serverItemId)
        assertNull(oversized.advice.serverItemId)
    }

    @Test
    fun `the hysteresis counters are read but a runaway value is dropped`() {
        val sample = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 30, "desired_buffer_seconds": 44.0, "reserve_transitions": 9}}""")
        ) as BufferAdviceReading.Accepted
        val runaway = PlaybackBufferAdviceReader.read(
            dto("""{"adaptive_buffering": {"target_buffer_seconds": 30, "reserve_transitions": 9e18}}""")
        ) as BufferAdviceReading.Accepted

        assertEquals(44.0, sample.advice.desiredSeconds!!, 1e-9)
        assertEquals(9, sample.advice.transitions)
        assertNull(runaway.advice.transitions)
    }
}
