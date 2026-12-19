package com.adulthub.tv.data.resolver

import com.adulthub.tv.data.api.VersionDiscoveryDto
import com.adulthub.tv.data.local.SettingsDataStore
import okhttp3.ResponseBody
import retrofit2.Response

/** Resolves the configured origin for each call while reusing Retrofit clients per origin. */
class DynamicResolverApi(
    private val client: ResolverApiClient,
    private val settingsDataStore: SettingsDataStore
) : ResolverApi {
    private suspend fun api(): ResolverApi {
        val configuredUrl = settingsDataStore.getResolverBaseUrl()
        check(configuredUrl.isNotBlank()) { "Set a Resolver URL in Settings before using channel features" }
        val allowedUrl = settingsDataStore.requireAllowedServiceUrl(configuredUrl).normalized
        return client.create(allowedUrl)
    }

    override suspend fun getCategories(): List<CategoryDto> = api().getCategories()

    override suspend fun getCategoryVideos(
        channelId: String,
        page: Int,
        sort: String,
        minDuration: Int?
    ): List<VideoDto> = api().getCategoryVideos(channelId, page, sort, minDuration)

    override suspend fun getChannelHistory(
        channelId: String,
        limit: Int,
        offsetId: Long?
    ): TelegramHistoryResponseDto = api().getChannelHistory(channelId, limit, offsetId)

    override suspend fun search(query: String, provider: String): List<VideoDto> = api().search(query, provider)

    override suspend fun getPerformerBio(name: String): PerformerBioDto = api().getPerformerBio(name)

    override suspend fun getVersion(): VersionDiscoveryDto = api().getVersion()

    override suspend fun generatePhashV1(authorization: String, body: PhashGenerationRequest): PhashGenerationDto = api().generatePhashV1(authorization, body)

    override suspend fun getPhashJobV1(authorization: String, jobId: String): PhashJobStatusDto = api().getPhashJobV1(authorization, jobId)

    override suspend fun getPhashThumbnailV1(authorization: String, videoId: String): Response<ResponseBody> = api().getPhashThumbnailV1(authorization, videoId)

    override suspend fun getPhashThumbnail(authorization: String, videoId: String): Response<ResponseBody> = api().getPhashThumbnail(authorization, videoId)

    override suspend fun generatePhash(authorization: String, body: PhashGenerationRequest): PhashGenerationDto = api().generatePhash(authorization, body)

    override suspend fun getPhashJob(authorization: String, jobId: String): PhashJobStatusDto = api().getPhashJob(authorization, jobId)

    override suspend fun getVideoVariants(videoId: String): VideoVariantsDto = api().getVideoVariants(videoId)
}
