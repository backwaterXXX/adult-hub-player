package com.adulthub.tv.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * `GET /api/v1/playback/capabilities`, answered with `Cache-Control: private, no-store`.
 *
 * Every value stays a raw JSON element on purpose. The route is older than its payload:
 * backend 0.8.23 answers `adaptive_buffering` with eleven fields (its own fallback answer has
 * eight), the reserve-hysteresis branch adds five additive ones, and the same route answers
 * *without* the object when the server fails to build the advice. Rejecting the whole answer
 * because one field arrived in an unexpected shape would throw away advice that is perfectly
 * usable, so the response is stored untouched and interpreted by `PlaybackBufferAdviceReader`.
 *
 * The endpoint refuses every query parameter with HTTP 400. What the client may say is which
 * playback session it asks for, in the `X-Playback-Session-Id` header the player already uses for
 * its Range requests; from 0.8.25 the answer declares whose film it describes with
 * `advice_scope`, `advice_bound` and `advice_item_id`, and an answer from an older server declares
 * nothing. The bitrate is still not negotiable from here.
 *
 * Backend reference: `resolver/desktop_api.py` (`get_playback_capabilities`) and
 * `resolver/telegram_stream.py` (`get_adaptive_advice`).
 */
@Serializable
data class PlaybackCapabilitiesDto(
    @SerialName("adaptive_buffering") val adaptiveBuffering: JsonElement? = null,
    @SerialName("seek_alignment_bytes") val seekAlignmentBytes: JsonElement? = null,
    @SerialName("streaming_protocols") val streamingProtocols: JsonElement? = null,
    @SerialName("supported_containers") val supportedContainers: JsonElement? = null,
    @SerialName("pinned_representation_required") val pinnedRepresentationRequired: JsonElement? = null,
    @SerialName("supports_head_requests") val supportsHeadRequests: JsonElement? = null
) {
    /** The advice object as sent; empty when it is absent, `null` or not an object. */
    fun adaptiveBufferingFields(): Map<String, JsonElement> = adaptiveBuffering as? JsonObject ?: emptyMap()
}

/**
 * A JSON number literal.
 *
 * `"21"` (quoted), `true` and `null` are all refused: a value that changed type between
 * releases is a value this client was not given, not a value it may reinterpret.
 */
internal fun Map<String, JsonElement>.numberField(name: String): Double? {
    val primitive = this[name] as? JsonPrimitive
    val value = primitive?.takeIf { !it.isString }?.content?.toDoubleOrNull()
    return value?.takeIf { it.isFinite() }
}

/** An integral, non-negative JSON number, or null when the value is not one. */
internal fun Map<String, JsonElement>.wholeNumberField(name: String, max: Long): Long? {
    val value = numberField(name) ?: return null
    val whole = value.toLong()
    return whole.takeIf { value >= 0.0 && value <= max.toDouble() && it.toDouble() == value }
}

/** A JSON string, or null for a number, a boolean, `null` or an absent field. */
internal fun Map<String, JsonElement>.stringField(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * A JSON boolean literal.
 *
 * `booleanOrNull` reads the *content*, so a quoted `"true"` passes it: the primitive has to be
 * unquoted as well, or a server that changed the type of a field is believed instead of refused.
 */
internal fun Map<String, JsonElement>.booleanField(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
