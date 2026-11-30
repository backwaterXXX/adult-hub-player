package com.adulthub.tv.data.api

import android.content.Context
import com.adulthub.tv.data.local.SettingsDataStore
import io.mockk.mockk
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A 401 is replayed only inside the session that sent the request.
 *
 * A refresh of the same session may be replayed with the fresh token. A sign-in
 * of another account may not: replaying then would send the previous account's
 * request — a write included — with the token of the new account.
 */
class ClientSessionRetryTest {

    private val serverUrl = "https://adulthub.example.com"

    private fun newManager(): AdultHubClientManager = AdultHubClientManager(
        context = mockk<Context>(relaxed = true),
        settingsDataStore = mockk<SettingsDataStore>(relaxed = true)
    )

    private fun watchRequest(token: String, tag: RequestSessionTag?): Request {
        val builder = Request.Builder()
            .url("$serverUrl/api/v1/user/watch/video-1")
            .put("""{"position_seconds":120}""".toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Bearer $token")
        if (tag != null) builder.tag(RequestSessionTag::class.java, tag)
        return builder.build()
    }

    private fun unauthorized(request: Request): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(401)
        .message("Unauthorized")
        .body("".toResponseBody("application/json".toMediaType()))
        .build()

    @Test
    fun `a token refreshed by the same session is replayed with the fresh token`() {
        val clientManager = newManager()
        clientManager.updateSession(serverUrl, "token-a", "user-a", refreshToken = "refresh-a")
        val sentSession = clientManager.getSessionSnapshot()!!
        val request = watchRequest("token-a", RequestSessionTag(sentSession.identity, "token-a"))

        // Another request of the same session refreshed the token while this one was in flight.
        assertTrue(clientManager.updateTokensIfMatches("token-a", "token-a2", "refresh-a2"))

        val retried = clientManager.retryRequestAfterUnauthorized(unauthorized(request))

        assertEquals("Bearer token-a2", retried?.header("Authorization"))
        assertEquals("user-a", clientManager.currentUserId)
    }

    @Test
    fun `a request of the previous account is not replayed after another account signed in`() {
        val clientManager = newManager()
        clientManager.updateSession(serverUrl, "token-a", "user-a", refreshToken = "refresh-a")
        val sentSession = clientManager.getSessionSnapshot()!!
        val request = watchRequest("token-a", RequestSessionTag(sentSession.identity, "token-a"))

        // The viewer signs in as somebody else before the 401 of the old request arrives.
        clientManager.updateSession(serverUrl, "token-b", "user-b", refreshToken = "refresh-b")

        assertNull(clientManager.retryRequestAfterUnauthorized(unauthorized(request)))
        assertEquals("token-b", clientManager.currentAccessToken)
    }

    @Test
    fun `a request without a session tag keeps the token it was sent with`() {
        val clientManager = newManager()
        clientManager.updateSession(serverUrl, "token-b", "user-b", refreshToken = "refresh-b")

        val retried = clientManager.retryRequestAfterUnauthorized(unauthorized(watchRequest("token-a", null)))

        assertNull(retried)
    }

    @Test
    fun `a request of a cleared session is not replayed`() {
        val clientManager = newManager()
        clientManager.updateSession(serverUrl, "token-a", "user-a", refreshToken = "refresh-a")
        val sentSession = clientManager.getSessionSnapshot()!!
        val request = watchRequest("token-a", RequestSessionTag(sentSession.identity, "token-a"))

        clientManager.clearSession()

        assertNull(clientManager.retryRequestAfterUnauthorized(unauthorized(request)))
    }
}
