package com.adulthub.tv.data.local

import com.adulthub.tv.data.model.AuthState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountScopeTest {

    private val firstSession = AuthState.Authenticated(
        serverUrl = "https://jellyfin.example.org",
        userId = "user-1",
        accessToken = "token-one",
        username = "user",
        serverName = "Jellyfin"
    )

    private val refreshedSession = firstSession.copy(accessToken = "token-two", refreshToken = "refresh-two")
    private val secondSession = firstSession.copy(accessToken = "token-three", userId = "user-2")

    /** The same account signs in again, so only the marker differs. */
    private val sameAccountNewSignIn = firstSession.copy(accessToken = "token-four")

    private class FakeAuthDataStore(initial: PersistedSession) {
        val session = MutableStateFlow(initial)

        fun asStore(): AuthDataStore {
            val store = mockk<AuthDataStore>()
            every { store.sessionSnapshot } returns session.map { it }
            every { store.authState } returns session.map { it.state }
            coEvery { store.getSessionSnapshot() } coAnswers { session.value }
            return store
        }
    }

    private fun storeOf(session: PersistedSession): AuthDataStore = FakeAuthDataStore(session).asStore()

    @Test
    fun `the owner takes both fields from one session snapshot`() = runTest(timeout = 120.seconds) {
        val scope = AccountScope(storeOf(PersistedSession(firstSession, marker = "marker-one")))

        val owner = scope.currentOwner()

        assertEquals(
            SessionOwner(
                accountKey = AccountScope.keyOf(firstSession),
                sessionMarker = AccountScope.markerOf(PersistedSession(firstSession, marker = "marker-one"))
            ),
            owner
        )
    }

    @Test
    fun `an owner is current only when both the account and the session match`() = runTest(timeout = 120.seconds) {
        val fake = FakeAuthDataStore(PersistedSession(firstSession, marker = "marker-one"))
        val scope = AccountScope(fake.asStore())

        val owner = scope.currentOwner()
        assertTrue(scope.isCurrent(owner))
        assertFalse(scope.isCurrent(owner.copy(accountKey = "another-account")))
        assertFalse(scope.isCurrent(owner.copy(sessionMarker = "another-session")))

        fake.session.value = PersistedSession(sameAccountNewSignIn, marker = "marker-two")
        assertFalse(scope.isCurrent(owner))
        assertEquals(owner.accountKey, scope.currentOwner().accountKey)
        assertNotEquals(owner.sessionMarker, scope.currentOwner().sessionMarker)
    }

    @Test
    fun `a refreshed token keeps the identity of the session`() = runTest(timeout = 120.seconds) {
        val fake = FakeAuthDataStore(PersistedSession(firstSession, marker = "marker-one"))
        val scope = AccountScope(fake.asStore())

        val owner = scope.currentOwner()
        // The server rotated the token while the request was running.
        fake.session.value = PersistedSession(refreshedSession, marker = "marker-one")

        assertTrue(scope.isCurrent(owner))
        assertEquals(owner, scope.currentOwner())
    }

    @Test
    fun `a new sign-in of the same account changes the identity of the session`() = runTest(timeout = 120.seconds) {
        val fake = FakeAuthDataStore(PersistedSession(firstSession, marker = "marker-one"))
        val scope = AccountScope(fake.asStore())

        val owner = scope.currentOwner()
        // Signing in again also rotates the token, so only the marker tells them apart.
        fake.session.value = PersistedSession(refreshedSession, marker = "marker-two")

        assertFalse(scope.isCurrent(owner))
        assertEquals(owner.accountKey, scope.currentOwner().accountKey)
        assertNotEquals(owner.sessionMarker, scope.currentOwner().sessionMarker)
    }

    @Test
    fun `a session stored before markers existed falls back to the token digest`() {
        val stored = PersistedSession(firstSession, marker = "")
        val readAgain = PersistedSession(firstSession, marker = "")
        val rotated = PersistedSession(refreshedSession, marker = "")

        assertEquals(AccountScope.markerOf(stored), AccountScope.markerOf(readAgain))
        assertNotEquals(AccountScope.markerOf(stored), AccountScope.markerOf(rotated))
        assertEquals(AccountScope.ANONYMOUS_KEY, AccountScope.keyOf(AuthState.NotAuthenticated))
    }
}
