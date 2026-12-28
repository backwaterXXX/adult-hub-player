package com.adulthub.tv.data.api

/** Verbatim shape of `AdultHubClientManager.SessionIdentity` (serverUrl, userId, generation). */
data class SessionIdentity(
    val serverUrl: String,
    val userId: String,
    val generation: Long
)
