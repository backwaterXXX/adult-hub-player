package com.adulthub.tv.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.adulthub.tv.diagnostics.AppLog as Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Observes device network availability so TV playback can recover after connectivity returns.
 */
interface PlaybackConnectivitySource {
    data class State(
        val online: Boolean,
        val networkEpoch: Long
    )

    val state: StateFlow<State>

    fun release() = Unit
}

object NoPlaybackConnectivity : PlaybackConnectivitySource {
    private val alwaysOnline = MutableStateFlow(
        PlaybackConnectivitySource.State(online = true, networkEpoch = 0L)
    )

    override val state: StateFlow<PlaybackConnectivitySource.State> = alwaysOnline.asStateFlow()
}

/**
 * Tracks network availability transitions and monotonic epochs without Android framework coupling.
 *
 * The initial registration callback on Android reports the already-active network immediately.
 * Comparing against [trackedNetwork] avoids treating that initial callback as a fresh network
 * return when connectivity was never lost.
 */
internal class NetworkEpochTracker(
    initialOnline: Boolean,
    initialNetwork: Any? = null
) {
    private var online = initialOnline
    private var networkEpoch = 0L
    private var trackedNetwork: Any? = if (initialOnline) initialNetwork else null

    fun snapshot(): PlaybackConnectivitySource.State = PlaybackConnectivitySource.State(
        online = online,
        networkEpoch = networkEpoch
    )

    fun onAvailable(network: Any): PlaybackConnectivitySource.State {
        val transitioned = !online || (trackedNetwork != null && trackedNetwork != network)
        trackedNetwork = network
        online = true
        if (transitioned) {
            networkEpoch += 1L
        }
        return snapshot()
    }

    fun onLost(network: Any): PlaybackConnectivitySource.State {
        if (trackedNetwork == null || trackedNetwork == network) {
            trackedNetwork = null
            online = false
        }
        return snapshot()
    }

    fun onUnavailable(): PlaybackConnectivitySource.State {
        trackedNetwork = null
        online = false
        return snapshot()
    }
}

private const val CONNECTIVITY_TAG = "PlaybackConnectivity"

/**
 * Monitors default network transitions via [ConnectivityManager] for Android TV playback recovery.
 */
internal class AndroidPlaybackConnectivitySource(
    context: Context
) : PlaybackConnectivitySource {
    private val lock = Any()
    private val connectivityManager = context.applicationContext
        .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val tracker: NetworkEpochTracker
    private val _state: MutableStateFlow<PlaybackConnectivitySource.State>
    override val state: StateFlow<PlaybackConnectivitySource.State>

    private var callback: ConnectivityManager.NetworkCallback? = null

    init {
        val initialActive = readInitialNetwork(connectivityManager)
        tracker = NetworkEpochTracker(
            initialOnline = initialActive != null,
            initialNetwork = initialActive
        )
        _state = MutableStateFlow(tracker.snapshot())
        state = _state.asStateFlow()
        registerCallback()
    }

    private fun registerCallback() {
        val manager = connectivityManager ?: return
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(lock) {
                    _state.value = tracker.onAvailable(network)
                }
            }

            override fun onLost(network: Network) {
                synchronized(lock) {
                    _state.value = tracker.onLost(network)
                }
            }

            override fun onUnavailable() {
                synchronized(lock) {
                    _state.value = tracker.onUnavailable()
                }
            }
        }
        try {
            manager.registerDefaultNetworkCallback(networkCallback)
            callback = networkCallback
        } catch (error: SecurityException) {
            Log.w(CONNECTIVITY_TAG, "Cannot observe network state (${error.javaClass.simpleName})")
        } catch (error: IllegalArgumentException) {
            Log.w(CONNECTIVITY_TAG, "Cannot register network callback (${error.javaClass.simpleName})")
        }
    }

    override fun release() {
        val manager = connectivityManager ?: return
        val registered = callback ?: return
        callback = null
        try {
            manager.unregisterNetworkCallback(registered)
        } catch (error: IllegalArgumentException) {
            Log.d(CONNECTIVITY_TAG, "Network callback already unregistered (${error.javaClass.simpleName})")
        }
    }

    /** The link the stream runs over, and only when it really carries internet. */
    private fun readInitialNetwork(manager: ConnectivityManager?): Network? {
        val active = manager?.activeNetwork
        val capabilities = active?.let { manager.getNetworkCapabilities(it) }
        return active?.takeIf { capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true }
    }
}
