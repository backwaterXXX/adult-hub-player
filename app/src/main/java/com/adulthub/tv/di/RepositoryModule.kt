package com.adulthub.tv.di

import com.adulthub.tv.data.local.AccountScope
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.repository.AuthRepository
import com.adulthub.tv.data.repository.ChannelRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.PersonRepository
import com.adulthub.tv.data.repository.PlaybackRepository
import com.adulthub.tv.data.repository.StudioRepository
import com.adulthub.tv.ui.components.PlaybackPrewarmController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

val repositoryModule = module {
    single { AuthRepository(get(), get(), get()) }
    single {
        LibraryRepository(get(), get(), get<TelegramProgressStore>(), get(), get<PlaybackRepository>()::updatePlayedStatus)
    }
    single { PersonRepository(get(), get(), get()) }
    single { StudioRepository(get(), get()) }
    single {
        val scope = get<CoroutineScope>()
        val accountScope = get<AccountScope>()
        val settingsDataStore = get<SettingsDataStore>()
        val channelRepository = ChannelRepository(
            resolverApi = get(),
            accountScope = get(),
            resolverOrigin = { settingsDataStore.getResolverBaseUrl() }
        )
        // Cached videos belong to one account and one resolver origin.
        scope.launch {
            combine(accountScope.accountKey, settingsDataStore.resolverBaseUrl) { accountKey, resolverUrl ->
                "$accountKey|$resolverUrl"
            }
                .distinctUntilChanged()
                .drop(1)
                .collect { channelRepository.invalidateCache() }
        }
        channelRepository
    }
    single {
        val playbackRepository = PlaybackRepository(get(), get())
        val scope = get<CoroutineScope>()
        val accountScope = get<AccountScope>()
        // Playback durations and played flags belong to one account.
        scope.launch {
            accountScope.accountKey
                .distinctUntilChanged()
                .drop(1)
                .collect { playbackRepository.invalidateCache() }
        }
        playbackRepository
    }
    // Focus-time prewarm hints: one settled D-pad focus, one request.
    @Suppress("TooGenericExceptionCaught") // DIAGNOSTIC BUILD: PW2 toast needs the broad catch
    single {
        val playbackRepository = get<PlaybackRepository>()
        PlaybackPrewarmController(
            scope = get(),
            prewarm = { videoId ->
                // DIAGNOSTIC BUILD: PW2 shows the POST outcome on screen; the
                // TV drops app logcat, so a toast is the only readable trace.
                // Revert together with the PW1 toast and the rethrow in
                // PlaybackRepository.prewarm.
                try {
                    playbackRepository.prewarm(videoId)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        android.widget.Toast.makeText(
                            androidContext(),
                            "PW2: POST ok",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        android.widget.Toast.makeText(
                            androidContext(),
                            "PW2 ✗ ${error.message}",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )
    }
}
