package com.adulthub.tv.ui.navigation

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavHostController
import com.adulthub.tv.BuildConfig
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.api.PlaybackReceiverDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.compose.koinInject

@Composable
internal fun ReceivePlaybackEffect(nav: NavHostController) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val client: AdultHubClientManager = koinInject()
    LaunchedEffect(lifecycleOwner, nav, client) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            client.playbackReceiverOwner.collectLatest { owner ->
                if (owner == null || owner != client.currentSessionIdentity()) return@collectLatest
                val api = client.getApiOrNull() ?: return@collectLatest
                val name = "${BuildConfig.CLIENT_NAME} · ${Build.MODEL}".take(80)
                try {
                    while (client.currentSessionIdentity() == owner) {
                        val busy = nav.currentDestination?.route !in receiverRoutes
                        val pending = client.incomingPlayback
                        try {
                            val result = client.pendingPlaybackResult
                            if (result != null) {
                                client.completePlaybackHandoff(result.first, result.second)
                            } else if (!busy && pending != null) {
                                client.completePlaybackHandoff(pending, started = false)
                            }
                            val command = withTimeoutOrNull(8_000L) {
                                api.receivePlayback(PlaybackReceiverDto(name, busy)).command
                            }
                            if (command != null && client.currentSessionIdentity() == owner &&
                                client.playbackReceiverOwner.value == owner
                            ) {
                                client.incomingPlayback = command
                                if (nav.currentDestination?.route in receiverRoutes) {
                                    nav.navigate(Screen.Player.createRoute(command.videoId, resume = false)) {
                                        launchSingleTop = true
                                    }
                                } else {
                                    client.completePlaybackHandoff(command, started = false)
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Keep listening across temporary network failures and older backends.
                        }
                        delay(4_000L)
                    }
                } finally {
                    client.incomingPlayback = null
                    client.pendingPlaybackResult = null
                    if (client.currentSessionIdentity() == owner) {
                        withContext(NonCancellable) {
                            withTimeoutOrNull(2_000L) { runCatching { api.stopReceivingPlayback() } }
                        }
                    }
                }
            }
        }
    }
}

private val receiverRoutes = setOf(
    Screen.Home.route, Screen.Library.route, Screen.Search.route,
    Screen.Settings.route, Screen.ItemDetail.route, Screen.PersonDetail.route
)
