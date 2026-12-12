package com.adulthub.tv

import android.app.Application
import android.graphics.Bitmap
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.request.crossfade
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.AccountScope
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.network.AccountScopedImageKeyer
import com.adulthub.tv.data.network.ImageTokenOriginPolicy
import com.adulthub.tv.data.update.AppUpdateManager
import com.adulthub.tv.di.appModule
import com.adulthub.tv.di.repositoryModule
import com.adulthub.tv.di.viewModelModule
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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

    /** Account namespace of the pictures the loader fetches next. */
    private val imageAccountKey = AtomicReference(AccountScope.ANONYMOUS_KEY)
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
                // The three reads each wait on DataStore I/O, so they overlap instead of
                // queueing one behind the other: the startup block lasts the slowest read,
                // not the sum of all three.
                val cleartextOrigins = async { settingsDataStore.refreshApprovedCleartextOriginsSnapshot() }
                val resolverUrl = async { settingsDataStore.refreshResolverBaseUrlSnapshot() }
                // The image loader reads the limit when it is created, which happens
                // before the collectors below run: a saved "off" has to be known now.
                val cacheLimit = async { imageCacheLimitMb.set(settingsDataStore.cacheLimitMb.first()) }
                cleartextOrigins.await()
                resolverUrl.await()
                cacheLimit.await()
            }
        }

        applicationScope.launch {
            launch {
                runCatching {
                    settingsDataStore.cacheLimitMb.collect(::applyImageCacheLimit)
                }
            }
            launch {
                // Pictures of the signed-in server are cached per account.
                runCatching {
                    GlobalContext.get().get<AccountScope>().accountKey.collect(imageAccountKey::set)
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
                add(
                    AccountScopedImageKeyer(
                        accountKey = { imageAccountKey.get() },
                        carriesCredentials = { url ->
                            ImageTokenOriginPolicy.allows(
                                url,
                                listOf(clientManager.currentServerUrl, settingsDataStore.resolverBaseUrlSnapshot())
                            )
                        }
                    )
                )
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

    /**
     * Applies a new image cache limit to the running loader where it can.
     *
     * The size of a disk cache is fixed when it is created, so a new size still
     * needs a restart. "Off" is a privacy choice, so it takes effect immediately:
     * the cached pictures are deleted and the loader stops writing new ones.
     */
    @OptIn(DelicateCoilApi::class)
    private fun applyImageCacheLimit(limitMb: Int) {
        val previous = imageCacheLimitMb.getAndSet(limitMb)
        if (previous == limitMb || limitMb > 0) return
        runCatching {
            val loader = SingletonImageLoader.get(this)
            if (loader.defaults.diskCachePolicy != CachePolicy.DISABLED) {
                SingletonImageLoader.setUnsafe(
                    loader.newBuilder()
                        .diskCachePolicy(CachePolicy.DISABLED)
                        .build()
                )
            }
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }
    }
}
