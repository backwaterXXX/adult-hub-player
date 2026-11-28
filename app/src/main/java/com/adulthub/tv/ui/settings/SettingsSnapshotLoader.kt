package com.adulthub.tv.ui.settings

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import coil.Coil
import coil.annotation.ExperimentalCoilApi
import com.adulthub.tv.R
import com.adulthub.tv.data.local.BufferProfile
import com.adulthub.tv.data.local.ResolverUrlSource
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.UserScopedDataMigration
import com.adulthub.tv.data.model.AuthState
import com.adulthub.tv.data.repository.AuthRepository
import com.adulthub.tv.data.repository.ChannelRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.ui.components.userFacingMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import retrofit2.HttpException

private data class AuthSnapshot(
    val serverUrl: String,
    val serverName: String,
    val username: String,
    val userId: String
)

internal suspend fun loadSettingsSnapshotInto(
    current: SettingsUiState,
    context: Context,
    authRepository: AuthRepository,
    libraryRepository: LibraryRepository,
    settingsDataStore: SettingsDataStore,
    channelRepository: ChannelRepository?,
    userScopedDataMigration: UserScopedDataMigration?
): SettingsUiState {
    val authState = authRepository.authState.firstOrNull()
    val auth = when (authState) {
        is AuthState.Authenticated -> AuthSnapshot(
            serverUrl = authState.serverUrl,
            serverName = authState.serverName.ifEmpty { context.getString(R.string.settings_server_name_default) },
            username = authState.username,
            userId = authState.userId
        )

        else -> AuthSnapshot(serverUrl = "", serverName = "", username = "", userId = "")
    }

    val libraryId = settingsDataStore.selectedLibraryId.firstOrNull().orEmpty()
    val libraryName = settingsDataStore.selectedLibraryName.firstOrNull().orEmpty()
    val resolverUrl = settingsDataStore.resolverBaseUrl.firstOrNull() ?: SettingsDataStore.DEFAULT_RESOLVER_URL
    val resolverUrlSource = settingsDataStore.resolverBaseUrlSource.firstOrNull() ?: ResolverUrlSource.DEFAULT
    val approvedHttpOrigins = settingsDataStore.approvedCleartextOrigins.firstOrNull().orEmpty()
    val cacheLimit = settingsDataStore.cacheLimitMb.firstOrNull() ?: SettingsDataStore.DEFAULT_CACHE_LIMIT_MB
    val phashOnPlayback = settingsDataStore.phashOnPlayback.firstOrNull() ?: false
    val bufferProfile = settingsDataStore.bufferProfile.firstOrNull() ?: BufferProfile.STANDARD
    val lowRamMode = settingsDataStore.lowRamMode.firstOrNull() ?: false
    val seekStepSec = settingsDataStore.seekStepSec.firstOrNull() ?: SettingsDataStore.DEFAULT_SEEK_STEP_SEC
    val savedHomeCategoryIds = settingsDataStore.selectedHomeCategoryIds.firstOrNull()
    val hiddenChannels = settingsDataStore.hiddenChannelIds.firstOrNull().orEmpty()
    val excluded = settingsDataStore.excludedTags.firstOrNull().orEmpty()
    val pendingImport = runCatching { userScopedDataMigration?.hasPendingImport() }.getOrNull() ?: false

    val libraries = libraryRepository.getLibraries().getOrDefault(emptyList())
    val homeCategories = libraryRepository.getGenres(limit = 200).getOrDefault(emptyList())
    val selectedHomeCategoryIds = savedHomeCategoryIds ?: homeCategories.take(2).map { it.id }.toSet()

    // An id alone tells the viewer nothing about the channel they hid, but the titles
    // live behind the resolver, so they are only requested when there is a list to label.
    val hiddenChannelNames = if (hiddenChannels.isEmpty()) {
        emptyMap()
    } else {
        channelRepository?.getCategories()?.getOrDefault(emptyList())
            ?.associate { channel -> channel.id to channel.title }
            ?: emptyMap()
    }

    return current.copy(
        serverUrl = auth.serverUrl,
        serverName = auth.serverName,
        username = auth.username,
        userId = auth.userId,
        selectedLibraryId = libraryId,
        selectedLibraryName = libraryName.ifEmpty { context.getString(R.string.settings_no_library_selected) },
        resolverBaseUrl = resolverUrl,
        resolverBaseUrlSource = resolverUrlSource,
        resolverUrlDraft = resolverUrl,
        approvedCleartextOrigins = approvedHttpOrigins,
        cacheLimitMb = cacheLimit,
        phashOnPlayback = phashOnPlayback,
        bufferProfile = bufferProfile,
        lowRamMode = lowRamMode,
        seekStepSec = seekStepSec,
        availableHomeCategories = homeCategories,
        selectedHomeCategoryIds = selectedHomeCategoryIds,
        hiddenChannelIds = hiddenChannels,
        hiddenChannelNames = hiddenChannelNames,
        excludedTags = excluded,
        availableLibraries = libraries,
        hasPendingHistoryImport = pendingImport
    )
}

@OptIn(ExperimentalCoilApi::class)
internal fun clearCoilImageCache(context: Context): Boolean = runCatching {
    val imageLoader = Coil.imageLoader(context)
    imageLoader.memoryCache?.clear()
    imageLoader.diskCache?.clear()
}.isSuccess

internal suspend fun writeDiagnosticsToDestination(
    context: Context,
    destination: Uri,
    report: String
): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
        val output = context.contentResolver.openOutputStream(destination, "wt")
            ?: error("Could not open the selected destination")
        output.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
    }
}

internal fun shareDiagnosticsFile(context: Context, destination: Uri) {
    runCatching {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, destination)
            clipData = ClipData.newUri(context.contentResolver, "Adult Hub diagnostics", destination)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(
            shareIntent,
            context.getString(R.string.settings_diagnostics_share_title)
        ).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }
}

/**
 * A 404 or 405 from the Resolver endpoint means the address answers but does
 * not serve the Resolver, which is the LAN Jellyfin fallback case. Other
 * failures stay generic, so a timeout is not reported as a wrong address.
 */
internal fun Throwable?.isResolverNotServed(): Boolean = this is HttpException && code() in setOf(404, 405)

internal fun <T> formatConnectionMessage(context: Context, result: Result<T>): String = result.fold(
    onSuccess = { context.getString(R.string.settings_connection_connected) },
    onFailure = { error ->
        context.getString(
            R.string.settings_connection_unavailable,
            error.userFacingMessage(context, R.string.settings_error_request_failed)
        ).take(100)
    }
)
