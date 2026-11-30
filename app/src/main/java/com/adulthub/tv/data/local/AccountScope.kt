package com.adulthub.tv.data.local

import com.adulthub.tv.data.model.AuthState
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * Supplies the key that namespaces user-scoped data.
 *
 * Watch history, playback progress, search history, persisted resolver jobs and
 * the selected library belong to one account. Namespacing them by account keeps
 * a shared TV from showing the previous user's data to the next one, and keeps
 * the data of a signed-out account out of reach until that account signs in
 * again.
 */
interface AccountKeyProvider {
    /** Emits the key of the signed-in account, or [AccountScope.ANONYMOUS_KEY]. */
    val accountKey: Flow<String>

    /** The key of the account that is signed in right now. */
    suspend fun currentKey(): String

    companion object {
        /** Provider used when no session is bound, for example in unit tests. */
        val ANONYMOUS: AccountKeyProvider = object : AccountKeyProvider {
            override val accountKey: Flow<String> = flowOf(AccountScope.ANONYMOUS_KEY)
            override suspend fun currentKey(): String = AccountScope.ANONYMOUS_KEY
        }
    }
}

/**
 * Identifies the account and the session an asynchronous operation belongs to.
 *
 * The owner is captured when the operation starts, never when it finishes. A
 * result that arrives after the account or the session changed is stale: it
 * must not be written into the new account and it must not fill the cache of
 * the new session.
 *
 * A token refresh keeps the owner, because it continues the same sign-in; a new
 * sign-in of the same account gets a new one.
 */
data class SessionOwner(
    /** Namespace of the account the operation belongs to. */
    val accountKey: String,
    /** Changes with every sign-in, also for a new session of the same account. */
    val sessionMarker: String
)

/**
 * Provides the owner of an asynchronous operation.
 */
interface SessionOwnerProvider {
    /** The owner of the session that is active right now. */
    suspend fun currentOwner(): SessionOwner

    /** True when the given owner still belongs to the active session. */
    suspend fun isCurrent(owner: SessionOwner): Boolean
}

/**
 * Derives the account key from the persisted Jellyfin session.
 *
 * The key is a digest of the server URL and the user id: it is stable across
 * restarts, it cannot be turned back into a URL or a user name, and it leaves
 * no personally identifiable information in the preferences file.
 */
class AccountScope(
    private val authDataStore: AuthDataStore
) : AccountKeyProvider,
    SessionOwnerProvider {
    override val accountKey: Flow<String> = authDataStore.sessionSnapshot
        .map { session -> keyOf(session.state) }
        .distinctUntilChanged()

    override suspend fun currentKey(): String = accountKey.first()

    /**
     * The marker of the active session.
     *
     * It is a digest of the marker written at sign-in, so a new sign-in of the
     * same account produces a new value while a token refresh keeps it.
     */
    val sessionMarker: Flow<String> = authDataStore.sessionSnapshot
        .map { session -> markerOf(session) }
        .distinctUntilChanged()

    override suspend fun currentOwner(): SessionOwner = ownerOf(authDataStore.getSessionSnapshot())

    override suspend fun isCurrent(owner: SessionOwner): Boolean = ownerOf(authDataStore.getSessionSnapshot()) == owner

    companion object {
        /** Namespace used while no account is signed in. */
        const val ANONYMOUS_KEY = "anonymous"

        /**
         * Both fields come from one auth state, so an operation never captures the
         * key of one account together with the marker of another.
         */
        private fun ownerOf(session: PersistedSession): SessionOwner = SessionOwner(
            accountKey = keyOf(session.state),
            sessionMarker = markerOf(session)
        )

        fun keyOf(state: AuthState): String = when (state) {
            is AuthState.Authenticated -> digest(state.serverUrl, state.userId)
            else -> ANONYMOUS_KEY
        }

        /**
         * The marker of a session.
         *
         * The value written at sign-in is part of the digest, so every sign-in
         * produces its own marker even when the account stays the same, while a
         * refreshed token leaves the marker untouched. A session stored before
         * markers existed falls back to the token digest until it is refreshed
         * with a marker.
         */
        fun markerOf(session: PersistedSession): String = when (val state = session.state) {
            is AuthState.Authenticated -> digest(
                state.serverUrl,
                "${state.userId}|${session.marker.ifBlank { state.accessToken }}"
            )

            else -> ANONYMOUS_KEY
        }

        /** Stable, non-reversible identifier of one server and user pair. */
        fun digest(serverUrl: String, userId: String): String {
            val bytes = MessageDigest.getInstance("SHA-256")
                .digest("$serverUrl|$userId".toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }.take(16)
        }
    }
}
