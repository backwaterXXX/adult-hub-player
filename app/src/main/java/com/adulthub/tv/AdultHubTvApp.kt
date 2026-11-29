package com.adulthub.tv

import android.app.Application
import android.graphics.Bitmap
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.request.crossfade
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.network.ImageTokenOriginPolicy
import com.adulthub.tv.data.update.AppUpdateManager
import com.adulthub.tv.di.appModule
import com.adulthub.tv.di.repositoryModule
import com.adulthub.tv.di.viewModelModule
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin

class AdultHubTvApp :
    Application(),
    SingletonImageLoader.Factory {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val imageCacheLimitMb = AtomicInteger(SettingsDataStore.DEFAULT_CACHE_LIMIT_MB)
    private val settingsDataStore: SettingsDataStore by lazy { GlobalContext.get().get() }

    override fun onCreate() {
        super.onCreate()

        startKoin {
            androidContext(this@AdultHubTvApp)
            modules(
                appModule,
                repositoryModule,
                viewModelModule
            )
        }

        if (!BuildConfig.DEBUG) GlobalContext.get().get<AppUpdateManager>().checkAutomaticallyIfDue()

        // The cleartext consent and the resolver snapshots are warmed once, synchronously:
        // the network interceptors cannot suspend, and their cold-snapshot fallbacks would
        // otherwise block every OkHttp thread that races the background refresh at startup.
        runCatching {
            runBlocking {
                settingsDataStore.refreshApprovedCleartextOriginsSnapshot()
                settingsDataStore.refreshResolverBaseUrlSnapshot()
            }
        }

        applicationScope.launch {
            launch {
                runCatching {
                    settingsDataStore.cacheLimitMb.collect(imageCacheLimitMb::set)
                }
            }
            launch {
                // Keeps the cleartext consent snapshot in sync with the persisted policy.
                runCatching {
                    settingsDataStore.approvedCleartextOrigins.collect { }
                }
            }
            launch {
                runCatching {
                    settingsDataStore.refreshApprovedCleartextOriginsSnapshot()
                }
            }
            launch {
                // The image loader reads the Resolver address without suspending.
                runCatching {
                    settingsDataStore.refreshResolverBaseUrlSnapshot()
                }
            }
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val cacheLimitMb = imageCacheLimitMb.get()
        val clientManager = GlobalContext.get().get<AdultHubClientManager>()
        val cleartextInterceptor = GlobalContext.get().get<com.adulthub.tv.data.network.CleartextOriginInterceptor>()
        val imageHttpClient = OkHttpClient.Builder()
            .addNetworkInterceptor(cleartextInterceptor)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val urlString = request.url.toString()
                try {
                    settingsDataStore.requireAllowedImageUrl(urlString)
                } catch (error: Exception) {
                    throw IOException("Blocked image request to an unapproved HTTP origin", error)
                }
                val token = clientManager.currentAccessToken
                val mayCarryToken = ImageTokenOriginPolicy.allows(
                    urlString,
                    listOf(clientManager.currentServerUrl, settingsDataStore.resolverBaseUrlSnapshot())
                )
                val authenticatedRequest = if (mayCarryToken && !token.isNullOrBlank()) {
                    request.newBuilder().header("Authorization", "Bearer $token").build()
                } else {
                    request.newBuilder().removeHeader("Authorization").build()
                }
                chain.proceed(authenticatedRequest)
            }
            .build()

        com.adulthub.tv.diagnostics.AppLog.i(
            "AdultHubTvApp",
            "Coil ImageLoader initialized: memoryCache=15% RAM, diskCache=${cacheLimitMb}MB, RGB_565"
        )

        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { imageHttpClient }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.15)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizeBytes(cacheLimitMb.coerceAtLeast(1).toLong() * 1024L * 1024L)
                    .build()
            }
            .diskCachePolicy(if (cacheLimitMb <= 0) CachePolicy.DISABLED else CachePolicy.ENABLED)
            .crossfade(false)
            .bitmapConfig(Bitmap.Config.RGB_565)
            .allowHardware(true)
            .build()
    }
}
