package com.adulthub.tv.player

import com.adulthub.tv.data.api.PlaybackCapabilitiesDto
import com.adulthub.tv.data.api.booleanField
import com.adulthub.tv.data.api.numberField
import com.adulthub.tv.data.api.stringField
import com.adulthub.tv.data.api.wholeNumberField
import kotlinx.serialization.json.JsonElement

/** Narrowest reserve worth committing; below this the player refills on every tick. */
internal const val TV_BUFFER_MIN_TARGET_SECONDS: Double = 1.0

/**
 * Deepest reserve the client will build.
 *
 * `BufferProfile.LARGE` already ships 120 s to the same heap, so a server asking for more
 * buys nothing this client cannot already afford and only widens the byte exposure.
 */
internal const val TV_BUFFER_MAX_TARGET_SECONDS: Double = 120.0

private const val MAX_ADVICE_MILLIS: Long = 600_000L
private const val MAX_ADVICE_COUNTER: Long = 1_000_000L
private const val MEMORY_PRESSURE_RETIRE_THRESHOLD: Double = 0.85

/** A stream key is a few dozen characters; a longer name is not one. */
private const val MAX_ADVICE_ITEM_ID_CHARS = 128

/** The profile names `get_adaptive_advice` can answer with; anything else is unknown text. */
private val KNOWN_PROFILES = setOf("fast_start", "standard", "large", "low_memory")

/**
 * The part of the capabilities answer the TV buffer policy acts on.
 *
 * `maxBufferMs` and `rebufferMs` are the two `LoadControl` durations the contract names directly,
 * and they stay nullable: an older server may send the seconds and nothing else, and the shape is
 * then derived from the reserve instead of being invented.
 *
 * `minBufferMs` is deliberately not a watermark here. It is the floor of the server's own read
 * loop for the profile it names, so treating it as one would raise a reserve that hysteresis is
 * holding, or that a memory bound just shrank — undoing the asymmetry this whole layer exists for.
 * It is kept as contract evidence and used to reject a reply whose own bounds contradict.
 *
 * [bound] and [serverItemId] are the backend's own statement about whose film the numbers
 * describe (`advice_scope`, `advice_bound`, `advice_item_id`, additive in 0.8.25). They are
 * nullable because the answer this client ships against is 0.8.24, which declares nothing: a
 * server that does not say is treated as the unbound process-wide advice it always was, and a
 * server that says "not bound" is refused rather than believed.
 */
data class PlaybackBufferAdvice(
    val targetSeconds: Double,
    val minBufferMs: Int?,
    val maxBufferMs: Int?,
    val rebufferMs: Int?,
    val profileId: String?,
    val reason: String?,
    val memoryPressure: Double?,
    val reserveHeld: Boolean,
    val desiredSeconds: Double?,
    val transitions: Int?,
    val bound: Boolean? = null,
    val serverItemId: String? = null
) {
    /**
     * True when the server says the reserve is being squeezed, so a shallower target may be
     * taken at once instead of waiting out the retire dwell.
     */
    val signalsMemoryPressure: Boolean
        get() = profileId == "low_memory" ||
            reason?.contains("memory_pressure") == true ||
            (memoryPressure?.let { it >= MEMORY_PRESSURE_RETIRE_THRESHOLD } == true)
}

/**
 * Result of reading one capabilities answer.
 *
 * [Rejected] carries a stable reason for the logs and the tests — `no_response`,
 * `no_adaptive_buffering`, `no_target_seconds`, `target_not_positive` or
 * `limits_inconsistent`; it always means "keep the profile the viewer chose", never
 * "the server is broken".
 */
sealed interface BufferAdviceReading {
    data class Accepted(val advice: PlaybackBufferAdvice, val targetWasClamped: Boolean) : BufferAdviceReading
    data class Rejected(val reason: String) : BufferAdviceReading
}

object PlaybackBufferAdviceReader {

    /**
     * Turns the raw answer into one advice sample.
     *
     * Only the reserve itself is mandatory: without `target_buffer_seconds` there is nothing
     * to commit. Every other field is either used or dropped on its own, so a reply from
     * 0.8.23 (no hysteresis fields) reads exactly like the newer reply with them absent.
     */
    fun read(dto: PlaybackCapabilitiesDto?): BufferAdviceReading {
        if (dto == null) return BufferAdviceReading.Rejected("no_response")
        val fields = dto.adaptiveBufferingFields()
        return when {
            fields.isEmpty() -> BufferAdviceReading.Rejected("no_adaptive_buffering")
            else -> readFields(fields)
        }
    }

    /** One field at a time is dropped or kept; only a missing reserve makes the answer useless. */
    private fun readFields(fields: Map<String, JsonElement>): BufferAdviceReading {
        val rawTarget = fields.numberField("target_buffer_seconds")
            ?: return BufferAdviceReading.Rejected("no_target_seconds")
        val minBufferMs = fields.millisField("min_buffer_ms")
        val maxBufferMs = fields.millisField("max_buffer_ms")
        return when {
            rawTarget <= 0.0 -> BufferAdviceReading.Rejected("target_not_positive")

            // A reply whose own floor sits above its own ceiling describes no window this client
            // could build, so the whole sample is evidence that cannot be trusted.
            minBufferMs != null && maxBufferMs != null && minBufferMs > maxBufferMs ->
                BufferAdviceReading.Rejected("limits_inconsistent")

            else -> accepted(fields, rawTarget, minBufferMs, maxBufferMs)
        }
    }

    private fun accepted(
        fields: Map<String, JsonElement>,
        rawTarget: Double,
        minBufferMs: Int?,
        maxBufferMs: Int?
    ): BufferAdviceReading.Accepted {
        val target = rawTarget.coerceIn(TV_BUFFER_MIN_TARGET_SECONDS, TV_BUFFER_MAX_TARGET_SECONDS)
        val reason = fields.stringField("reason")
        return BufferAdviceReading.Accepted(
            advice = PlaybackBufferAdvice(
                targetSeconds = target,
                minBufferMs = minBufferMs,
                maxBufferMs = maxBufferMs,
                rebufferMs = fields.millisField("rebuffer_ms"),
                profileId = fields.stringField("recommended_profile")?.takeIf { it in KNOWN_PROFILES },
                reason = reason,
                memoryPressure = fields.numberField("memory_pressure")?.takeIf { it in 0.0..1.0 },
                // 0.8.23 has no reserve_held field; the server marked a hold inside `reason`.
                reserveHeld = fields.booleanField("reserve_held") ?: reason?.endsWith("+held") == true,
                desiredSeconds = fields.numberField("desired_buffer_seconds")
                    ?.takeIf { it > 0.0 }
                    ?.coerceIn(TV_BUFFER_MIN_TARGET_SECONDS, TV_BUFFER_MAX_TARGET_SECONDS),
                transitions = fields.wholeNumberField("reserve_transitions", MAX_ADVICE_COUNTER)?.toInt(),
                // Absent on a 0.8.24 answer, and a field of the wrong type is read as absent:
                // the binding is an declaration the client may act on, not one it may invent.
                bound = fields.booleanField("advice_bound"),
                serverItemId = fields.stringField("advice_item_id")
                    ?.takeIf { it.length <= MAX_ADVICE_ITEM_ID_CHARS }
            ),
            targetWasClamped = target != rawTarget
        )
    }

    private fun Map<String, JsonElement>.millisField(name: String): Int? = wholeNumberField(name, MAX_ADVICE_MILLIS)?.toInt()
}
