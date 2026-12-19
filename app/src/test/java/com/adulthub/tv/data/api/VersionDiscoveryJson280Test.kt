package com.adulthub.tv.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * SEEK58: Reproduces the Android TV 0.1.122 "unexpected json token at offset 280" error.
 *
 * Root cause: the production server (backend 0.8.7) returns
 *   "playback_quality_metrics_version": 2   (integer)
 * inside the "capabilities" object. A client DTO that declares
 *   capabilities: Map<String, Boolean>
 * asks kotlinx.serialization to parse the integer `2` as a Boolean literal.
 * The streaming parser reads `2` (offset 279), hits the closing `}` delimiter
 * (offset 280), fails to coerce "2" into a Boolean, and reports the error at
 * offset 280 — exactly the byte after the new field.
 *
 * The fix (already on this branch, commit 3518e12) changed the DTO to
 *   capabilities: Map<String, JsonElement>
 * which accepts any JSON value type. This test pins both behaviours so the
 * old DTO can never silently regress back.
 */
class VersionDiscoveryJson280Test {

    /** Exact 500-byte production response from GET /api/v1/version (backend 0.8.7). */
    private val productionResponse =
        "{\"api_version\":\"1.0.0\",\"supported_versions\":[\"1.0.0\"],\"server_version\":\"0.8.7\"," +
            "\"status\":\"ok\",\"capabilities\":{\"desktop_api\":true,\"tv_pairing\":true," +
            "\"direct_play\":true,\"user_state\":true,\"similar_videos\":true,\"transcoding\":false," +
            "\"video_phash\":true,\"playback_quality_metrics_version\":2},\"endpoints\":{" +
            "\"auth\":\"/api/v1/auth\",\"catalog\":\"/api/v1/catalog\"," +
            "\"channels\":\"/api/v1/catalog/channels\",\"playback\":\"/api/v1/playback\"," +
            "\"user\":\"/api/v1/user\",\"artwork\":\"/api/v1/artwork\"," +
            "\"video_phash\":\"/api/v1/video-phash\"}}"

    /** Identical configuration to AdultHubClientManager's private Json instance. */
    private val appJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }

    /**
     * The pre-fix DTO shape (commit 49a9192, version 0.1.121): capabilities as
     * Map<String, Boolean>. Any non-boolean capability value breaks discovery.
     */
    @Serializable
    private data class LegacyVersionDiscoveryDto(
        @SerialName("api_version") val apiVersion: String = "",
        @SerialName("server_version") val serverVersion: String = "",
        @SerialName("status") val status: String = "",
        @SerialName("capabilities") val capabilities: Map<String, Boolean> = emptyMap(),
        @SerialName("endpoints") val endpoints: Map<String, String> = emptyMap(),
    )

    @Test
    fun `production response has integer 2 at offset 279 and closing brace at offset 280`() {
        val bytes = productionResponse.toByteArray(Charsets.UTF_8)
        assertEquals(500, bytes.size)
        assertEquals('2'.code.toByte(), bytes[279])
        assertEquals('}'.code.toByte(), bytes[280])
        assertEquals(','.code.toByte(), bytes[281])
        // Sanity: the field name ends right before the value.
        val fieldTail = productionResponse.substring(240, 280)
        assertTrue(fieldTail.endsWith("\"playback_quality_metrics_version\":2"))
    }

    @Test
    fun `legacy DTO with Map<String Boolean> fails on production response`() {
        try {
            appJson.decodeFromString(LegacyVersionDiscoveryDto.serializer(), productionResponse)
            fail("Legacy Map<String, Boolean> DTO should NOT parse the integer capability value")
        } catch (expected: SerializationException) {
            val message = expected.message ?: ""
            println("SEEK58 legacy-DTO error (app config): $message")
            // Parser chokes on `2` at offset 279 or on the `}` delimiter at offset 280,
            // depending on the kotlinx.serialization version's reporting strategy.
            assertTrue(
                "Expected offset 279 or 280 in error, got: $message",
                message.contains("279") || message.contains("280"),
            )
        }
    }

    @Test
    fun `legacy DTO also fails with minimal ignoreUnknownKeys-only config`() {
        // Isolates the variable: the failure is caused by the DTO type, not by
        // isLenient/coerceInputValues in the app config.
        val minimalJson = Json { ignoreUnknownKeys = true }
        try {
            minimalJson.decodeFromString(LegacyVersionDiscoveryDto.serializer(), productionResponse)
            fail("Legacy DTO should fail regardless of Json configuration")
        } catch (expected: SerializationException) {
            val message = expected.message ?: ""
            println("SEEK58 legacy-DTO error (minimal config): $message")
            assertTrue(
                "Expected offset 279 or 280 in error, got: $message",
                message.contains("279") || message.contains("280"),
            )
        }
    }

    @Test
    fun `fixed DTO with Map<String JsonElement> parses full production response`() {
        val result = appJson.decodeFromString(VersionDiscoveryDto.serializer(), productionResponse)
        assertEquals("1.0.0", result.apiVersion)
        assertEquals("0.8.7", result.serverVersion)
        assertEquals("ok", result.status)
        assertEquals(2, result.intCapability("playback_quality_metrics_version"))
        assertEquals(true, result.booleanCapability("video_phash"))
        assertEquals(true, result.booleanCapability("direct_play"))
        assertEquals(false, result.booleanCapability("transcoding"))
        assertEquals("/api/v1/video-phash", result.endpoints["video_phash"])
        assertEquals(2, playbackQualityMetricsVersionOf(result))
    }

    @Test
    fun `fixed DTO tolerates boolean string and missing metrics field`() {
        // Backward compatibility: older servers may send booleans or omit the field.
        val older = appJson.decodeFromString(
            VersionDiscoveryDto.serializer(),
            "{\"server_version\":\"0.8.5\",\"capabilities\":{\"direct_play\":true},\"endpoints\":{}}",
        )
        assertEquals(1, playbackQualityMetricsVersionOf(older))
        assertEquals(null, older.intCapability("playback_quality_metrics_version"))
        assertEquals(true, older.booleanCapability("direct_play"))
    }
}
