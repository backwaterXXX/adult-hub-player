package com.adulthub.tv.di

import com.adulthub.tv.BuildConfig
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.AccountKeyProvider
import com.adulthub.tv.data.local.AccountScope
import com.adulthub.tv.data.local.AuthDataStore
import com.adulthub.tv.data.local.KeyStoreCrypto
import com.adulthub.tv.data.local.PhashJobStore
import com.adulthub.tv.data.local.SearchHistoryStore
import com.adulthub.tv.data.local.SessionOwnerProvider
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.local.UserScopedDataMigration
import com.adulthub.tv.data.local.WatchHistoryStore
import com.adulthub.tv.data.network.CleartextOriginInterceptor
import com.adulthub.tv.data.resolver.DynamicResolverApi
import com.adulthub.tv.data.resolver.PhashEndpointResolver
import com.adulthub.tv.data.resolver.ResolverApi
import com.adulthub.tv.data.resolver.ResolverApiClient
import com.adulthub.tv.data.update.AppUpdateManager
import com.adulthub.tv.data.update.AppUpdateRepository
import com.adulthub.tv.player.NoTvBufferAdvice
import com.adulthub.tv.player.PlaybackPolicyInterceptor
import com.adulthub.tv.player.TvBufferBudget
import com.adulthub.tv.player.TvBufferController
import com.adulthub.tv.player.TvBufferWindowSource
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import org.koin.android.ext.koin.androidContext
import org.koin.core.qualifier.named
import org.koin.dsl.binds
import org.koin.dsl.module

const val PLAYBACK_HTTP_CLIENT = "playback_http_client"

/**
 * The live half of the adaptive reserve: whether a committed advice may deepen a player that is
 * already running, instead of only sizing the next one. Off, the way the backend's
 * `PLAYBACK_BUFFER_HYSTERESIS_ENABLED` is off — the advice ships, the layer that touches a film the
 * viewer is watching waits for a box to be seen holding the deeper reserve without stalling.
 */
private const val TV_LIVE_BUFFER_RESERVE = false

val appModule = module {
    single { KeyStoreCrypto() }
    single { AuthDataStore(androidContext(), get()) }
    // Namespaces user-scoped data so one account never sees the data of another.
    // The interface bindings keep one shared instance for the stores, for the
    // session owner and for the concrete scope.
    single { AccountScope(get()) } binds arrayOf(
        AccountKeyProvider::class,
        SessionOwnerProvider::class
    )
    single { SettingsDataStore(androidContext(), get(), authDataStore = get(), accountKeyProvider = get()) }
    single { TelegramProgressStore(androidContext(), accountKeyProvider = get()) }
    single { PhashJobStore(androidContext(), accountKeyProvider = get()) }
    single { WatchHistoryStore(androidContext(), accountKeyProvider = get()) }
    single { SearchHistoryStore(androidContext(), accountKeyProvider = get()) }
    single { UserScopedDataMigration(get(), get(), get(), get(), get()) }
    single { CleartextOriginInterceptor(get()) }
    single { AdultHubClientManager(androidContext(), get(), get()) }
    single { ResolverApiClient(cleartextInterceptor = get<CleartextOriginInterceptor>()) }
    single { kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO) }
    single {
        AppUpdateRepository(
            androidContext(),
            get(),
            cleartextInterceptor = get<CleartextOriginInterceptor>()
        )
    }
    // One client for every player instance: each visit to the screen used to create
    // its own dispatcher and connection pool.
    single(named(PLAYBACK_HTTP_CLIENT)) {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .addNetworkInterceptor(get<CleartextOriginInterceptor>())
            .addNetworkInterceptor(PlaybackPolicyInterceptor())
            .build()
    }
    single { AppUpdateManager(get(), get(), get(), androidContext()) }
    single { PhashEndpointResolver(apiClient = get(), settingsDataStore = get()) }
    single {
        com.adulthub.tv.player.PhashCoordinator(
            authDataStore = get(),
            clientManager = get(),
            settingsDataStore = get(),
            apiClient = get(),
            applicationScope = get(),
            jobStore = get(),
            accountScope = get(),
            context = androidContext(),
            endpointResolver = get()
        )
    }
    single<ResolverApi> { DynamicResolverApi(get(), get()) }
    // The adaptive playback reserve, or the absence of it. The mobile flavour resolves to the
    // no-op source: it never queries the capabilities endpoint and its player keeps the profile
    // the viewer chose, exactly as before. Only a TV box has to trade a heap it barely has
    // against a stall in the middle of a film.
    single<TvBufferWindowSource> {
        if (BuildConfig.FLAVOR != "tv") {
            NoTvBufferAdvice
        } else {
            val budget = TvBufferBudget(androidContext(), get())
            TvBufferController(
                apiProvider = { get<AdultHubClientManager>().getApiOrNull() },
                sessionProvider = { get<AdultHubClientManager>().currentSessionIdentity() },
                scope = get(),
                byteBudgetProvider = { budget.bytes() },
                liveReserveEnabled = TV_LIVE_BUFFER_RESERVE
            )
        }
    }
    single {
        com.adulthub.tv.player.PlaybackReporter(
            playbackRepository = get(),
            coroutineScope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
            )
        )
    }
}
