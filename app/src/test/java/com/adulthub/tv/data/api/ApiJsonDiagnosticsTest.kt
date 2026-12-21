package com.adulthub.tv.data.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

class ApiJsonDiagnosticsTest {

    @Serializable
    private data class LegacyVersionDto(
        @SerialName("capabilities") val capabilities: Map<String, Boolean> = emptyMap()
    )

    private val productionResponse =
        """{"api_version":"1.0.0","supported_versions":["1.0.0"],"server_version":"0.8.7","status":"ok","capabilities":{"desktop_api":true,"tv_pairing":true,"direct_play":true,"user_state":true,"similar_videos":true,"transcoding":false,"video_phash":true,"playback_quality_metrics_version":2},"endpoints":{"auth":"/api/v1/auth","catalog":"/api/v1/catalog","channels":"/api/v1/catalog/channels","playback":"/api/v1/playback","user":"/api/v1/user","artwork":"/api/v1/artwork","video_phash":"/api/v1/video-phash"}}"""

    @Test
    fun `safe endpoint templates do not expose dynamic ids or arbitrary paths`() {
        assertTrue(safeEndpointTemplate("GET", "/api/v1/version") == "GET /api/v1/version")
        assertTrue(
            safeEndpointTemplate("GET", "/api/v1/catalog/videos/telegram:-1001:2:20/similar") ==
                "GET /api/v1/catalog/videos/{id}/similar"
        )
        assertTrue(
            safeEndpointTemplate("GET", "/api/v1/catalog/videos/telegram:-1001:2:20") ==
                "GET /api/v1/catalog/videos/{id}"
        )
        assertTrue(safeEndpointTemplate("GET", "/api/v1/user/watch/private-id") == "GET /api/v1/user/watch/{id}")
        assertTrue(
            safeEndpointTemplate("POST", "/api/v1/playback/prewarm/private-id") ==
                "POST /api/v1/playback/prewarm/{id}"
        )
        assertTrue(safeEndpointTemplate("GET", "/some/private/path?token=secret") == "GET /api/v1/{other}")
    }

    @Test
    fun `diagnostic keeps stage status content type offset and field path without raw payload`() {
        val metadata = JsonResponseMetadata(
            stage = "GET /api/v1/version",
            status = 200,
            contentType = "application/json"
        )
        val error = SerializationException(
            "Unexpected JSON token at offset 280: Expected valid boolean literal prefix, but had '2' " +
                "at path: \$.capabilities['playback_quality_metrics_version']\n" +
                "JSON input: .....token=super-secret https://private.example body=raw-secret....."
        )
        val message = formatJsonDecodeFailure(metadata, LegacyVersionDto::class.java, error)
        assertTrue(message.contains("stage=GET /api/v1/version"))
        assertTrue(message.contains("status=200"))
        assertTrue(message.contains("contentType=application/json"))
        assertTrue(message.contains("expected=LegacyVersionDto"))
        assertTrue(message.contains("offset=280"))
        assertTrue(message.contains("fieldPath=\$.capabilities['playback_quality_metrics_version']"))
        assertFalse(message.contains("super-secret"))
        assertFalse(message.contains("private.example"))
        assertFalse(message.contains("raw-secret"))
        assertFalse(message.contains("JSON input"))
    }

    @Test
    fun `converter failure on real 0_8_7 bytes reports safe diagnostics without raw cause`() {
        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
            encodeDefaults = true
        }
        val delegate = json.asConverterFactory("application/json".toMediaType())
        val retrofit = Retrofit.Builder().baseUrl("https://example.invalid/").build()
        val converter = JsonDiagnosticConverterFactory(delegate)
            .responseBodyConverter(LegacyVersionDto::class.java, emptyArray<Annotation>(), retrofit)
        val metadata = JsonResponseMetadata(
            stage = "GET /api/v1/version",
            status = 200,
            contentType = "application/json"
        )
        val body = DiagnosticResponseBody(productionResponse.toResponseBody("application/json".toMediaType()), metadata)
        val failure = try {
            converter?.convert(body)
            null
        } catch (error: SerializationException) {
            error
        }
        assertTrue("legacy DTO must fail on the 0.8.7 response", failure != null)
        val message = failure?.message.orEmpty()
        assertTrue(message.contains("stage=GET /api/v1/version"))
        assertTrue(message.contains("status=200"))
        assertTrue(message.contains("contentType=application/json"))
        assertTrue(message.contains("expected=LegacyVersionDto"))
        assertTrue(message.contains("offset=279") || message.contains("offset=280"))
        assertTrue(message.contains("fieldPath=\$.capabilities['playback_quality_metrics_version']"))
        assertTrue(failure?.cause == null)
        assertFalse(message.contains("desktop_api"))
        assertFalse(message.contains("video_phash"))
        assertFalse(message.contains("JSON input"))
    }

    @Test
    fun `fixed production version DTO parses 0_8_7 response through diagnostic converter`() {
        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
            encodeDefaults = true
        }
        val delegate = json.asConverterFactory("application/json".toMediaType())
        val retrofit = Retrofit.Builder().baseUrl("https://example.invalid/").build()
        val converter = JsonDiagnosticConverterFactory(delegate)
            .responseBodyConverter(VersionDiscoveryDto::class.java, emptyArray<Annotation>(), retrofit)
        val metadata = JsonResponseMetadata(
            stage = "GET /api/v1/version",
            status = 200,
            contentType = "application/json"
        )
        val body = DiagnosticResponseBody(productionResponse.toResponseBody("application/json".toMediaType()), metadata)

        val result = converter?.convert(body) as VersionDiscoveryDto

        assertEquals("0.8.7", result.serverVersion)
        assertEquals(2, result.intCapability("playback_quality_metrics_version"))
        assertEquals(2, playbackQualityMetricsVersionOf(result))
    }

    @Test
    fun `diagnostic converter forwards requestBodyConverter for AdultHubApi login body`() = runBlocking {
        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
            encodeDefaults = true
        }
        var capturedRequestBody = ""
        val fakeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedRequestBody = buf.readUtf8()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """{"access_token":"tok","token_type":"Bearer","expires_in":900,"refresh_token":"ref","user":{"id":"u1","username":"alice"}}"""
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()
        val api = Retrofit.Builder()
            .baseUrl("https://example.invalid/")
            .client(fakeClient)
            .addConverterFactory(
                JsonDiagnosticConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            )
            .build()
            .create(AdultHubApi::class.java)

        val response = api.login(
            AuthLoginRequestDto(
                username = "alice",
                password = "secret",
                deviceName = "Pixel",
                deviceId = "dev-1"
            )
        )

        val sent = json.decodeFromString<AuthLoginRequestDto>(capturedRequestBody)
        assertEquals("alice", sent.username)
        assertEquals("secret", sent.password)
        assertEquals("Pixel", sent.deviceName)
        assertEquals("dev-1", sent.deviceId)
        assertEquals("tok", response.accessToken)
        assertEquals("alice", response.user.username)
    }
}
