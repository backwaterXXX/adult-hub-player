package com.adulthub.tv.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.adulthub.tv.data.model.AuthState
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.authDataStore: DataStore<Preferences> by preferencesDataStore(name = "auth_prefs")

/** One stored session: the authentication state and the marker of its sign-in. */
data class PersistedSession(
    val state: AuthState,
    /** Random value written on sign-in; a token refresh keeps it. */
    val marker: String
)

class AuthDataStore(
    context: Context,
    private val crypto: KeyStoreCrypto,
    private val dataStore: DataStore<Preferences> = context.authDataStore
) {
    private val encryptedValue = EncryptedPreferenceValue(crypto)

    companion object {
        private val KEY_SERVER_URL = stringPreferencesKey("server_url")
        private val KEY_USER_ID = stringPreferencesKey("user_id")
        private val KEY_USERNAME = stringPreferencesKey("username")
        private val KEY_SERVER_NAME = stringPreferencesKey("server_name")
        private val KEY_ENCRYPTED_TOKEN = stringPreferencesKey("encrypted_token")
        private val KEY_ENCRYPTED_REFRESH_TOKEN = stringPreferencesKey("encrypted_refresh_token")
        private val KEY_SESSION_MARKER = stringPreferencesKey("session_marker")
    }

    /**
     * The stored session together with the marker of its sign-in.
     *
     * Both values come from one preferences snapshot, so a caller can never pair
     * the account of one session with the marker of another.
     */
    val sessionSnapshot: Flow<PersistedSession> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences -> decodeSession(preferences) }

    val authState: Flow<AuthState> = sessionSnapshot.map { it.state }

    suspend fun getAuthState(): AuthState = getSessionSnapshot().state

    suspend fun getSessionSnapshot(): PersistedSession {
        val preferences = readPreferences()
        val decoded = decodeAuthState(preferences)
        if (decoded.unreadableToken != null) clearSessionIfTokenMatches(decoded.unreadableToken)
        if (decoded.corruptMetadata != null) clearSessionIfSnapshotMatches(decoded.corruptMetadata)
        return PersistedSession(decoded.state, preferences[KEY_SESSION_MARKER].orEmpty())
    }

    /**
     * Writes a sign-in marker for a session saved before markers existed.
     *
     * Without it a token refresh of that session would still look like a new
     * sign-in to everything that is bound to the session identity.
     */
    suspend fun ensureSessionMarker() {
        val preferences = readPreferences()
        if (decodeAuthState(preferences).state !is AuthState.Authenticated) return
        if (!preferences[KEY_SESSION_MARKER].isNullOrBlank()) return
        editSession { editable ->
            if (editable[KEY_ENCRYPTED_TOKEN] != null && editable[KEY_SESSION_MARKER].isNullOrBlank()) {
                editable[KEY_SESSION_MARKER] = newSessionMarker()
            }
        }
    }

    private suspend fun readPreferences(): Preferences = dataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .first()

    /** Encrypt existing plaintext session metadata without invalidating older installs. */
    suspend fun migrateSensitiveValues() {
        val snapshot = readPreferences()
        val sensitiveValues = listOf(
            KEY_SERVER_URL to snapshot[KEY_SERVER_URL],
            KEY_USER_ID to snapshot[KEY_USER_ID],
            KEY_USERNAME to snapshot[KEY_USERNAME],
            KEY_SERVER_NAME to snapshot[KEY_SERVER_NAME]
        )
        val replacements = sensitiveValues.mapNotNull { (key, oldValue) ->
            if (oldValue.isNullOrBlank() || encryptedValue.isEncrypted(oldValue)) {
                null
            } else {
                Triple(key, oldValue, encryptedValue.encode(oldValue))
            }
        }
        if (replacements.isEmpty()) return

        dataStore.edit { preferences ->
            replacements.forEach { (key, oldValue, newValue) ->
                if (preferences[key] == oldValue) preferences[key] = newValue
            }
        }
    }

    private suspend fun decodeAuthState(preferences: Preferences): DecodedAuthState {
        val rawServerUrl = preferences[KEY_SERVER_URL]
        val rawUserId = preferences[KEY_USER_ID]
        val rawUsername = preferences[KEY_USERNAME]
        val rawServerName = preferences[KEY_SERVER_NAME]
        val encryptedToken = preferences[KEY_ENCRYPTED_TOKEN]
        val encryptedRefreshToken = preferences[KEY_ENCRYPTED_REFRESH_TOKEN]

        val serverUrl = encryptedValue.decode(rawServerUrl)
        val userId = encryptedValue.decode(rawUserId)
        val decodedUsername = encryptedValue.decode(rawUsername)
        val decodedServerName = encryptedValue.decode(rawServerName)
        val username = decodedUsername ?: ""
        val serverName = decodedServerName ?: ""

        val metadataFailedToDecrypt = listOf(
            rawServerUrl to serverUrl,
            rawUserId to userId,
            rawUsername to decodedUsername,
            rawServerName to decodedServerName
        ).any { (stored, decoded) -> encryptedValue.isEncrypted(stored) && decoded == null }
        if (metadataFailedToDecrypt) {
            return DecodedAuthState(
                AuthState.NotAuthenticated,
                corruptMetadata = AuthSessionSnapshot(
                    serverUrl = rawServerUrl,
                    userId = rawUserId,
                    username = rawUsername,
                    serverName = rawServerName,
                    encryptedToken = encryptedToken
                )
            )
        }

        if (serverUrl.isNullOrBlank() || userId.isNullOrBlank() || encryptedToken.isNullOrBlank()) {
            return DecodedAuthState(AuthState.NotAuthenticated)
        }

        val decryptedToken = crypto.decrypt(encryptedToken)
        if (decryptedToken.isNullOrBlank()) {
            return DecodedAuthState(AuthState.NotAuthenticated, unreadableToken = encryptedToken)
        }
        val decryptedRefreshToken = encryptedRefreshToken?.let { crypto.decrypt(it) }
        return DecodedAuthState(
            AuthState.Authenticated(
                serverUrl = serverUrl,
                userId = userId,
                accessToken = decryptedToken,
                username = username,
                serverName = serverName,
                refreshToken = decryptedRefreshToken
            )
        )
    }

    suspend fun saveSession(
        serverUrl: String,
        userId: String,
        username: String,
        accessToken: String,
        serverName: String = "",
        refreshToken: String? = null
    ) {
        val encryptedToken = crypto.encrypt(accessToken)
        val encryptedRefreshToken = refreshToken?.let { crypto.encrypt(it) }
        val encryptedServerUrl = encryptedValue.encode(serverUrl)
        val encryptedUserId = encryptedValue.encode(userId)
        val encryptedUsername = encryptedValue.encode(username)
        val encryptedServerName = encryptedValue.encode(serverName)
        try {
            dataStore.edit { preferences ->
                preferences[KEY_SERVER_URL] = encryptedServerUrl
                preferences[KEY_USER_ID] = encryptedUserId
                preferences[KEY_USERNAME] = encryptedUsername
                preferences[KEY_SERVER_NAME] = encryptedServerName
                preferences[KEY_ENCRYPTED_TOKEN] = encryptedToken
                // A new sign-in gets a new identity; a token refresh keeps it.
                preferences[KEY_SESSION_MARKER] = newSessionMarker()
                if (encryptedRefreshToken != null) {
                    preferences[KEY_ENCRYPTED_REFRESH_TOKEN] = encryptedRefreshToken
                } else {
                    preferences.remove(KEY_ENCRYPTED_REFRESH_TOKEN)
                }
            }
        } catch (error: IOException) {
            // The session is not stored, so the login must not report success.
            throw IllegalStateException("The session could not be saved", error)
        }
    }

    suspend fun updateTokensIfOldTokenMatches(
        oldAccessToken: String,
        newAccessToken: String,
        newRefreshToken: String
    ): Boolean {
        val encryptedToken = crypto.encrypt(newAccessToken)
        val encryptedRefreshToken = crypto.encrypt(newRefreshToken)
        val currentEncryptedToken = readPreferences()[KEY_ENCRYPTED_TOKEN] ?: return false
        if (crypto.decrypt(currentEncryptedToken) != oldAccessToken) return false
        var updated = false
        editSession { preferences ->
            if (preferences[KEY_ENCRYPTED_TOKEN] == currentEncryptedToken) {
                preferences[KEY_ENCRYPTED_TOKEN] = encryptedToken
                preferences[KEY_ENCRYPTED_REFRESH_TOKEN] = encryptedRefreshToken
                updated = true
            }
        }
        return updated
    }

    suspend fun clearSession() {
        editSession { preferences ->
            preferences.clearAuthSession()
        }
    }

    /**
     * Clears the stored session only while its token is [accessToken].
     *
     * The encrypted token is re-checked inside the edit that removes the session,
     * so a login that completed while the token was being decrypted is never
     * deleted by a stale rejection.
     */
    suspend fun clearSessionIfAccessTokenMatches(accessToken: String): Boolean {
        val encryptedToken = readPreferences()[KEY_ENCRYPTED_TOKEN] ?: return false
        if (crypto.decrypt(encryptedToken) != accessToken) return false
        return clearSessionIfTokenMatches(encryptedToken)
    }

    private suspend fun clearSessionIfTokenMatches(encryptedToken: String): Boolean {
        var cleared = false
        editSession { preferences ->
            // A new login may have replaced the unreadable token while this value was being decrypted.
            if (preferences[KEY_ENCRYPTED_TOKEN] == encryptedToken) {
                preferences.clearAuthSession()
                cleared = true
            }
        }
        return cleared
    }

    private suspend fun clearSessionIfSnapshotMatches(snapshot: AuthSessionSnapshot) {
        editSession { preferences ->
            if (
                preferences[KEY_SERVER_URL] == snapshot.serverUrl &&
                preferences[KEY_USER_ID] == snapshot.userId &&
                preferences[KEY_USERNAME] == snapshot.username &&
                preferences[KEY_SERVER_NAME] == snapshot.serverName &&
                preferences[KEY_ENCRYPTED_TOKEN] == snapshot.encryptedToken
            ) {
                preferences.clearAuthSession()
            }
        }
    }

    /**
     * Reports a failed session write through the same boundary as every other
     * preference store, so a caller never has to handle a raw [IOException].
     */
    private suspend fun editSession(
        transform: (androidx.datastore.preferences.core.MutablePreferences) -> Unit
    ) {
        try {
            dataStore.edit { preferences -> transform(preferences) }
        } catch (error: IOException) {
            throw PreferenceWriteException("The session could not be cleared", error)
        }
    }

    private fun androidx.datastore.preferences.core.MutablePreferences.clearAuthSession() {
        remove(KEY_SERVER_URL)
        remove(KEY_USER_ID)
        remove(KEY_USERNAME)
        remove(KEY_SERVER_NAME)
        remove(KEY_ENCRYPTED_TOKEN)
        remove(KEY_ENCRYPTED_REFRESH_TOKEN)
        remove(KEY_SESSION_MARKER)
    }

    private suspend fun decodeSession(preferences: Preferences): PersistedSession = PersistedSession(
        state = decodeAuthState(preferences).state,
        marker = preferences[KEY_SESSION_MARKER].orEmpty()
    )

    private fun newSessionMarker(): String = UUID.randomUUID().toString()

    private data class DecodedAuthState(
        val state: AuthState,
        val unreadableToken: String? = null,
        val corruptMetadata: AuthSessionSnapshot? = null
    )

    private data class AuthSessionSnapshot(
        val serverUrl: String?,
        val userId: String?,
        val username: String?,
        val serverName: String?,
        val encryptedToken: String?
    )
}
