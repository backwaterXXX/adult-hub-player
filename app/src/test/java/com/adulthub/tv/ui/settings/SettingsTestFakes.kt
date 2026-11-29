package com.adulthub.tv.ui.settings

import com.adulthub.tv.data.local.AccountKeyProvider
import com.adulthub.tv.data.local.BufferProfile
import com.adulthub.tv.data.local.ResolverUrlSource
import com.adulthub.tv.data.local.SearchHistoryStore
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.local.TelegramProgressStore
import com.adulthub.tv.data.local.WatchHistoryStore
import com.adulthub.tv.data.model.AuthState
import com.adulthub.tv.data.model.TvCategory
import com.adulthub.tv.data.model.TvChannel
import com.adulthub.tv.data.repository.AuthRepository
import com.adulthub.tv.data.repository.ChannelRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.TvLibrary
import com.adulthub.tv.data.resolver.ResolverApi
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeWatchHistoryStore :
    WatchHistoryStore(
        context = mockk(relaxed = true),
        accountKeyProvider = AccountKeyProvider.ANONYMOUS,
        dataStore = mockk(relaxed = true)
    ) {
    var clearCount = 0
    override suspend fun clearHistory() {
        clearCount++
    }
}

internal class FakeTelegramProgressStore :
    TelegramProgressStore(
        context = mockk(relaxed = true),
        accountKeyProvider = AccountKeyProvider.ANONYMOUS,
        dataStore = mockk(relaxed = true)
    ) {
    var clearCount = 0
    override suspend fun clearAll() {
        clearCount++
    }
}

internal class FakeSearchHistoryStore :
    SearchHistoryStore(
        context = mockk(relaxed = true),
        accountKeyProvider = AccountKeyProvider.ANONYMOUS,
        dataStore = mockk(relaxed = true)
    ) {
    var clearCount = 0
    override suspend fun clearHistory() {
        clearCount++
    }
}

internal class FakeSettingsAuthRepo : AuthRepository(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)) {
    val authStateFlow = MutableStateFlow<AuthState>(
        AuthState.Authenticated(
            serverUrl = "https://jf.example.com",
            userId = "user-123",
            accessToken = "tok-abc",
            username = "admin",
            serverName = "Main Jellyfin"
        )
    )
    override val authState: Flow<AuthState> = authStateFlow
    var loggedOut = false
    var logoutResult: Result<Unit> = Result.success(Unit)

    override suspend fun logout(): Result<Unit> {
        loggedOut = true
        return logoutResult
    }
}

internal class FakeSettingsLibraryRepo : LibraryRepository(mockk(relaxed = true), mockk(relaxed = true)) {
    var librariesResult: Result<List<TvLibrary>> = Result.success(emptyList())
    var genresResult: Result<List<TvCategory>> = Result.success(emptyList())

    override suspend fun getLibraries(): Result<List<TvLibrary>> = librariesResult

    override suspend fun getGenres(parentId: String?, limit: Int): Result<List<TvCategory>> = genresResult
}

internal class FakeSettingsChannelRepo : ChannelRepository(mockk<ResolverApi>(relaxed = true)) {
    var categoriesResult: Result<List<TvChannel>> = Result.success(emptyList())

    override suspend fun getCategories(): Result<List<TvChannel>> = categoriesResult
}

internal class FakeSettingsDataStore : SettingsDataStore(mockk(relaxed = true)) {
    var lastSavedLibraryId: String? = "lib-1"
    var lastSavedLibraryName: String? = "Adult Movies"
    var lastSavedResolverUrl: String = ""
    var lastSavedCacheLimit: Int = 512
    var lastSavedPhashOnPlayback: Boolean = false
    var lastSavedBufferProfile: BufferProfile = BufferProfile.STANDARD
    var lastSavedLowRamMode: Boolean = false
    var lastSavedSeekStepSec: Int = 15

    override val selectedLibraryId = MutableStateFlow<String?>("lib-1")
    override val selectedLibraryName = MutableStateFlow<String?>("Adult Movies")
    override val resolverBaseUrl = MutableStateFlow("")
    override val resolverBaseUrlSource = MutableStateFlow(ResolverUrlSource.DEFAULT)
    override val approvedCleartextOrigins = MutableStateFlow<Set<String>>(emptySet())
    override val cacheLimitMb = MutableStateFlow(512)
    override val phashOnPlayback = MutableStateFlow(false)
    override val bufferProfile = MutableStateFlow(BufferProfile.STANDARD)
    override val lowRamMode = MutableStateFlow(false)
    override val seekStepSec = MutableStateFlow(15)
    override val selectedHomeCategoryIds = MutableStateFlow<Set<String>?>(null)
    override val hiddenChannelIds = MutableStateFlow<Set<String>>(emptySet())
    override val excludedTags = MutableStateFlow<Set<String>>(emptySet())

    override suspend fun hideChannel(channelId: String) {
        hiddenChannelIds.value = hiddenChannelIds.value + channelId
    }

    override suspend fun unhideChannel(channelId: String) {
        hiddenChannelIds.value = hiddenChannelIds.value - channelId
    }

    override suspend fun excludeTag(tag: String) {
        excludedTags.value = excludedTags.value + tag
    }

    override suspend fun removeExcludedTag(tag: String) {
        excludedTags.value = excludedTags.value - tag
    }

    override suspend fun isCleartextOriginApproved(url: String): Boolean = url.startsWith("https://") || url in approvedCleartextOrigins.value

    override suspend fun approveCleartextOrigin(url: String) {
        approvedCleartextOrigins.value = approvedCleartextOrigins.value + url
    }

    override suspend fun setSelectedLibrary(libraryId: String, libraryName: String) {
        lastSavedLibraryId = libraryId
        lastSavedLibraryName = libraryName
        selectedLibraryId.value = libraryId
        selectedLibraryName.value = libraryName
    }

    override suspend fun setResolverBaseUrl(url: String) {
        lastSavedResolverUrl = url
        resolverBaseUrl.value = url
    }

    override suspend fun setCacheLimitMb(limitMb: Int) {
        lastSavedCacheLimit = limitMb
        cacheLimitMb.value = limitMb
    }

    override suspend fun setPhashOnPlayback(enabled: Boolean) {
        lastSavedPhashOnPlayback = enabled
        phashOnPlayback.value = enabled
    }

    override suspend fun setBufferProfile(profile: BufferProfile) {
        lastSavedBufferProfile = profile
        bufferProfile.value = profile
    }

    override suspend fun setLowRamMode(enabled: Boolean) {
        lastSavedLowRamMode = enabled
        lowRamMode.value = enabled
    }

    override suspend fun setSeekStepSec(seconds: Int) {
        lastSavedSeekStepSec = seconds
        seekStepSec.value = seconds
    }

    var homeCategorySaveGate: CompletableDeferred<Unit>? = null

    override suspend fun setSelectedHomeCategoryIds(ids: Set<String>) {
        homeCategorySaveGate?.await()
        selectedHomeCategoryIds.value = ids
    }
}
