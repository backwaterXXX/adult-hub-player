package com.adulthub.tv.data.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capabilities endpoint is older than its payload, so the client model has to be: released
 * backend 0.8.23 answers `adaptive_buffering` with eleven fields from the stream manager and
 * eight from its own fallback, the reserve-hysteresis branch adds five more, and the same route
 * answers *without* the object when the server cannot build advice at all.
 *
 * These are type tests in the strict sense — a value that changed type between releases is a
 * value this client was not given, not one it may reinterpret. Nothing is coerced or defaulted.
 */
class PlaybackCapabilitiesDtoTest {

    /** Same switches as `AdultHubClientManager`, so the test decodes what the app decodes. */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }

    private val backendFallback = """
        {
          "streaming_protocols": ["http_range_rfc7233"],
          "supported_containers": ["video/mp4", "video/webm", "video/x-matroska"],
          "seek_alignment_bytes": 1048576,
          "pinned_representation_required": true,
          "supports_head_requests": true,
          "adaptive_buffering": {
            "recommended_profile": "standard",
            "target_buffer_seconds": 20.0,
            "min_buffer_ms": 6000,
            "max_buffer_ms": 40000,
            "rebuffer_ms": 2000,
            "parallel_downloads": 3,
            "reason": "default",
            "memory_pressure": null
          }
        }
    """.trimIndent()

    private val hysteresisBranch = """
        {
          "adaptive_buffering": {
            "recommended_profile": "large",
            "target_buffer_seconds": 45.0,
            "min_buffer_ms": 12000,
            "max_buffer_ms": 60000,
            "rebuffer_ms": 3500,
            "parallel_downloads": 3,
            "reason": "throughput",
            "memory_pressure": 0.41,
            "ewma_throughput_mbps": 26.4,
            "cancelled_post_seek_jobs": 2,
            "cancelled_post_seek_bytes": 1048576,
            "desired_buffer_seconds": 52.0,
            "reserve_held": false,
            "reserve_transitions": 7,
            "reserve_for_active_item": true,
            "abandoned_cancel_bytes": 0
          }
        }
    """.trimIndent()

    private fun fieldsOf(raw: String): Map<String, JsonElement> =
        json.decodeFromString(PlaybackCapabilitiesDto.serializer(), raw).adaptiveBufferingFields()

    private fun assertSeconds(expected: Double, actual: Double?) {
        assertNotNull("expected a number, got null", actual)
        assertEquals(expected, actual!!, 1e-9)
    }

    @Test
    fun `the 0_8_23 answer reads every field it offers`() {
        val fields = fieldsOf(backendFallback)

        assertEquals(8, fields.size)
        assertSeconds(20.0, fields.numberField("target_buffer_seconds"))
        assertEquals(40_000L, fields.wholeNumberField("max_buffer_ms", 600_000L))
        assertEquals(6_000L, fields.wholeNumberField("min_buffer_ms", 600_000L))
        assertEquals("default", fields.stringField("reason"))
        // Absent or JSON-null fields stay absent instead of becoming a guess.
        assertNull(fields.booleanField("reserve_held"))
        assertNull(fields.numberField("desired_buffer_seconds"))
        assertNull(fields.numberField("memory_pressure"))
        assertEquals(JsonNull, fields["memory_pressure"])
    }

    @Test
    fun `the additive hysteresis fields read as the values they are`() {
        val fields = fieldsOf(hysteresisBranch)

        assertSeconds(45.0, fields.numberField("target_buffer_seconds"))
        assertSeconds(52.0, fields.numberField("desired_buffer_seconds"))
        assertEquals(false, fields.booleanField("reserve_held"))
        assertEquals(7L, fields.wholeNumberField("reserve_transitions", 1_000_000L))
        assertEquals(true, fields.booleanField("reserve_for_active_item"))
        assertSeconds(0.41, fields.numberField("memory_pressure"))
        assertSeconds(26.4, fields.numberField("ewma_throughput_mbps"))
    }

    @Test
    fun `the rest of the contract keeps its types`() {
        val dto = json.decodeFromString(PlaybackCapabilitiesDto.serializer(), backendFallback)

        assertEquals(1_048_576.0, dto.seekAlignmentBytes!!.numberLiteral(), 1e-9)
        assertEquals(true, dto.pinnedRepresentationRequired!!.booleanLiteral())
        assertEquals(listOf("http_range_rfc7233"), dto.streamingProtocols!!.jsonArrayStrings())
        assertTrue(dto.supportedContainers!!.jsonArrayStrings().contains("video/mp4"))
        assertNull(dto.adaptiveBufferingFields()["unknown"])
    }

    @Test
    fun `an error body or an absent advice object is simply no advice`() {
        assertTrue(fieldsOf("""{"error": "Query parameters are strictly prohibited"}""").isEmpty())
        assertTrue(fieldsOf("""{"adaptive_buffering": null}""").isEmpty())
        assertTrue(fieldsOf("""{"adaptive_buffering": []}""").isEmpty())
        assertTrue(fieldsOf("""{"adaptive_buffering": "standard"}""").isEmpty())
        assertTrue(fieldsOf("{}").isEmpty())
    }

    @Test
    fun `a quoted number is a string and is refused`() {
        val fields = fieldsOf("""{"adaptive_buffering": {"target_buffer_seconds": "21"}}""")

        assertNull(fields.numberField("target_buffer_seconds"))
        assertNull(fields.wholeNumberField("target_buffer_seconds", 1_000L))
    }

    @Test
    fun `a boolean is not a number and a number is not a boolean`() {
        val fields = fieldsOf(
            """
            {"adaptive_buffering": {"reason": true, "reserve_held": 1,
             "target_buffer_seconds": true, "desired_buffer_seconds": 45}}
            """.trimIndent()
        )

        assertNull(fields.stringField("reason"))
        assertNull(fields.booleanField("reserve_held"))
        assertNull(fields.numberField("target_buffer_seconds"))
        assertSeconds(45.0, fields.numberField("desired_buffer_seconds"))
    }

    @Test
    fun `a quoted boolean is refused where a boolean is read`() {
        val fields = fieldsOf("""{"adaptive_buffering": {"reserve_held": "true"}}""")

        assertNull(fields.booleanField("reserve_held"))
    }

    @Test
    fun `a non integral or out of range counter is refused instead of truncated`() {
        val fields = fieldsOf(
            """
            {"adaptive_buffering": {"reserve_transitions": 2.5, "min_buffer_ms": -1,
             "max_buffer_ms": 999999999999, "rebuffer_ms": 2000.0}}
            """.trimIndent()
        )

        assertNull(fields.wholeNumberField("reserve_transitions", 1_000_000L))
        assertNull(fields.wholeNumberField("min_buffer_ms", 600_000L))
        assertNull(fields.wholeNumberField("max_buffer_ms", 600_000L))
        // A whole number written with a decimal point is still a whole number.
        assertEquals(2_000L, fields.wholeNumberField("rebuffer_ms", 600_000L))
    }

    @Test
    fun `a number the client cannot represent is refused`() {
        val fields = fieldsOf("""{"adaptive_buffering": {"target_buffer_seconds": 1e400, "reason": 1e-400}}""")

        // 1e400 is Infinity and 1e-400 is zero as a Double; neither is a usable value.
        assertNull(fields.numberField("target_buffer_seconds"))
        assertSeconds(0.0, fields.numberField("reason"))
    }

    @Test
    fun `an advice object of unexpected shape still yields the reserve it states`() {
        val fields = fieldsOf("""{"adaptive_buffering": {"target_buffer_seconds": 18.5}}""")

        assertSeconds(18.5, fields.numberField("target_buffer_seconds"))
        assertNull(fields.wholeNumberField("max_buffer_ms", 600_000L))
    }

    /** Guards against a future field quietly changing kind: the raw element keeps its own type. */
    private fun JsonElement.numberLiteral(): Double = (this as JsonPrimitive).content.toDouble()

    private fun JsonElement.booleanLiteral(): Boolean = (this as JsonPrimitive).booleanOrNull!!

    private fun JsonElement.jsonArrayStrings(): List<String> =
        (this as JsonArray).map { (it as JsonPrimitive).content }
}
