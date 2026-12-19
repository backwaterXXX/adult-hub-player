package com.adulthub.tv.data.resolver

import com.adulthub.tv.data.api.VersionDiscoveryDto
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

interface ResolverApi {

    @GET("admin/api/categories")
    suspend fun getCategories(): List<CategoryDto>

    @GET("admin/api/category/{channelId}")
    suspend fun getCategoryVideos(
        @Path("channelId") channelId: String,
        @Query("page") page: Int = 1,
        @Query("sort") sort: String = "latest",
        @Query("min_duration") minDuration: Int? = null
    ): List<VideoDto>

    @GET("admin/api/telegram/history/{channelId}")
    suspend fun getChannelHistory(
        @Path("channelId") channelId: String,
        @Query("limit") limit: Int = 100,
        @Query("offset_id") offsetId: Long? = null
    ): TelegramHistoryResponseDto

    @GET("admin/api/search")
    suspend fun search(
        @Query("q") query: String,
        @Query("provider") provider: String = "telegram"
    ): List<VideoDto>

    @GET("admin/api/performer-bio")
    suspend fun getPerformerBio(
        @Query("name") name: String
    ): PerformerBioDto

    @GET("api/v1/version")
    suspend fun getVersion(): VersionDiscoveryDto

    @POST("api/v1/video-phash/generate")
    suspend fun generatePhashV1(
        @Header("Authorization") authorization: String,
        @Body body: PhashGenerationRequest
    ): PhashGenerationDto

    @GET("api/v1/video-phash/jobs/{job_id}")
    suspend fun getPhashJobV1(
        @Header("Authorization") authorization: String,
        @Path("job_id") jobId: String
    ): PhashJobStatusDto

    @GET("api/v1/video-phash/thumbnail")
    suspend fun getPhashThumbnailV1(
        @Header("Authorization") authorization: String,
        @Query("video_id") videoId: String
    ): Response<ResponseBody>

    @GET("admin/api/v2/video-phash/thumbnail")
    suspend fun getPhashThumbnail(
        @Header("Authorization") authorization: String,
        @Query("video_id") videoId: String
    ): Response<ResponseBody>

    @POST("admin/api/v2/video-phash/generate")
    suspend fun generatePhash(
        @Header("Authorization") authorization: String,
        @Body body: PhashGenerationRequest
    ): PhashGenerationDto

    @GET("admin/api/v2/video-phash/jobs/{job_id}")
    suspend fun getPhashJob(
        @Header("Authorization") authorization: String,
        @Path("job_id") jobId: String
    ): PhashJobStatusDto

    @GET("admin/play/{videoId}/variants")
    suspend fun getVideoVariants(
        @Path("videoId") videoId: String
    ): VideoVariantsDto
}
