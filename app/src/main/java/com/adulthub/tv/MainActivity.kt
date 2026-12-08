package com.adulthub.tv

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import com.adulthub.tv.diagnostics.AppLog as Log
import com.adulthub.tv.ui.components.LocalNetworkPermissionHost
import com.adulthub.tv.ui.components.LocalPlaybackActivatePrewarm
import com.adulthub.tv.ui.components.LocalPlaybackPrewarm
import com.adulthub.tv.ui.components.PlaybackPrewarmController
import com.adulthub.tv.ui.navigation.AppNavigation
import com.adulthub.tv.ui.navigation.MobileAppNavigation
import com.adulthub.tv.ui.player.PlayerScreenState
import com.adulthub.tv.ui.theme.AdultHubMobileTheme
import com.adulthub.tv.ui.theme.AdultHubTvTheme
import org.koin.core.context.GlobalContext

private const val TAG = "MainActivity"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        )
        setContent {
            val prewarmController = remember { GlobalContext.get().get<PlaybackPrewarmController>() }
            val prewarm: (com.adulthub.tv.data.model.TvItem) -> Unit =
                remember(prewarmController) { { item -> prewarmController.onItemFocused(item) } }
            val activatePrewarm: (com.adulthub.tv.data.model.TvItem) -> Unit =
                remember(prewarmController) {
                    { item ->
                        // DIAGNOSTIC BUILD: surface the click-time prewarm state
                        // on screen; TV logcat drops app logs, so this is the
                        // only readable channel. Revert with the PW2 toast.
                        val status = prewarmController.onItemActivated(item)
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            "PW1: $status",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            CompositionLocalProvider(
                LocalPlaybackPrewarm provides prewarm,
                LocalPlaybackActivatePrewarm provides activatePrewarm
            ) {
                LocalNetworkPermissionHost(autoPrompt = true, touchUi = BuildConfig.FLAVOR == "mobile") {
                    if (BuildConfig.FLAVOR == "mobile") {
                        AdultHubMobileTheme {
                            MobileAppNavigation()
                        }
                    } else {
                        AdultHubTvTheme { AppNavigation() }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The player screen owns the keep screen on flag, it is restored after a pause.
        if (PlayerScreenState.isPlayerScreenVisible) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        Log.i(TAG, "onResume")
    }

    override fun onPause() {
        super.onPause()
        // Playback is paused by the player screen through the lifecycle observer, the flag is
        // released here so that a backgrounded app does not keep the screen awake.
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Log.i(TAG, "onPause")
    }

    override fun onStop() {
        super.onStop()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Log.i(TAG, "onStop")
    }
}
