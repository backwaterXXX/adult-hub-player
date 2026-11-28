package com.adulthub.tv.ui.auth

import com.adulthub.tv.data.model.ServerInfo
import com.adulthub.tv.data.repository.TvLibrary

data class ServerUiState(
    val serverUrl: String = "",
    val isConnecting: Boolean = false,
    val discoveredServers: List<ServerInfo> = emptyList(),
    val isDiscovering: Boolean = false,
    val errorMessage: String? = null,
    val pendingHttpConsentUrl: String? = null,
    val pendingHttpConsentRestoresSession: Boolean = false,
    /** The error belongs to the saved session, so a retry must restore it instead of a manual connect. */
    val sessionRestoreFailed: Boolean = false
)

data class LoginUiState(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val isSigningIn: Boolean = false,
    val errorMessage: String? = null
)

data class QuickConnectUiState(
    val serverUrl: String = "",
    val code: String = "",
    val secret: String = "",
    val isPolling: Boolean = false,
    val isAuthorized: Boolean = false,
    val isExpired: Boolean = false,
    val errorMessage: String? = null
)

data class LibrarySelectUiState(
    val libraries: List<TvLibrary> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null
)

sealed interface AuthNavEvent {
    data class NavigateToLogin(val serverUrl: String) : AuthNavEvent
    data object NavigateToQuickConnect : AuthNavEvent
    data object NavigateToLibrarySelect : AuthNavEvent
    data object NavigateToHome : AuthNavEvent
    data object NavigateToServer : AuthNavEvent
}
