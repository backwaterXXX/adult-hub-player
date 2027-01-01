package com.adulthub.tv.data.repository

import com.adulthub.tv.data.api.AdultHubApi
import com.adulthub.tv.data.api.CatalogVideoItemDto
import com.adulthub.tv.data.api.CatalogVideoListResponseDto
import io.mockk.coEvery
import io.mockk.mockk
import java.security.MessageDigest
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import retrofit2.Response

/**
 * One recorded `GET /api/v1/catalog/videos` call, mapped from the positional
 * parameters of [AdultHubApi.getVideos].
 */
internal data class FakeVideoRequest(
    val offset: Int,
    val limit: Int,
    val sort: String,
    val direction: String?,
    val channelId: String?,
    val category: String?,
    val studio: String?,
    val performerId: String?,
    val minDuration: Int?,
    val maxDuration: Int?,
    val quality: String?,
    val isFavorite: Boolean?,
    val unwatchedOnly: Boolean?,
    val excludeVideoId: String?,
    val seed: String?,
    val refresh: Boolean?
)

/**
 * A **mock** of the catalogue endpoint that replays the documented contract of
 * `backwaterXXX/adult-hub` so the client can be tested without a server:
 *
 * * `sort=random` orders the *fully filtered* set by `md5(v.id || seed), v.id` and answers
 *   `LIMIT limit + 1 OFFSET offset`, which is what the extra record behind `has_more` comes from.
 * * `seed` is the caller's walk, `refresh` makes the server mint a new seed instead.
 * * without a seed the server samples one hourly bucket and reports `has_more=false` at offset 0.
 * * `total_count` is the exact count of the filtered set.
 *
 * This is not the real SQL and proves nothing about PostgreSQL: the server-side distribution was
 * measured against a live database in `docs/local/zadania/2026-12-29/random57-result.md`. What is
 * verified here is that the client drives that contract correctly. The seed transform is a pure
 * hash, so every test stays deterministic and reproducible.
 */
internal class FakeCatalogServer(
    private val ids: List<String>,
    private val randomCapable: Boolean = true,
    private val rejectStatus: Int = 404,
    private val rejectBody: String? = null,
    private val unseededSample: Boolean = true,
    private val repeatFirstRecord: Boolean = false,
    private val emptyRandomPages: Boolean = false
) {
    val requests = mutableListOf<FakeVideoRequest>()

    fun api(): AdultHubApi {
        val api = mockk<AdultHubApi>()
        coEvery {
            api.getVideos(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        } coAnswers {
            answer(
                FakeVideoRequest(
                    offset = args[0] as Int,
                    limit = args[1] as Int,
                    sort = args[2] as String,
                    direction = args[3] as String?,
                    channelId = args[4] as String?,
                    category = args[6] as String?,
                    studio = args[8] as String?,
                    performerId = args[10] as String?,
                    minDuration = args[11] as Int?,
                    maxDuration = args[12] as Int?,
                    quality = args[13] as String?,
                    isFavorite = args[14] as Boolean?,
                    unwatchedOnly = args[16] as Boolean?,
                    excludeVideoId = args[17] as String?,
                    seed = args[18] as String?,
                    refresh = args[19] as Boolean?
                )
            )
        }
        return api
    }

    fun answer(request: FakeVideoRequest): CatalogVideoListResponseDto {
        requests += request
        if (request.sort == "random" && !randomCapable) throw httpException(rejectStatus, rejectBody)
        val effective = effectiveSeed(request)
        val eligible = request.excludeVideoId?.let { excluded -> ids.filter { it != excluded } } ?: ids
        val ordered = if (request.sort == "random") seededOrder(eligible, effective) else eligible
        val window = ordered.drop(request.offset).take(request.limit + 1)
        // Models a server whose seeded answer came back empty although the filtered set is not,
        // which the client must not read as "no results".
        val returned = if (emptyRandomPages && request.sort == "random") emptyList() else window.take(request.limit)
        val hasMore = window.size > request.limit && !sampleIsOneShot(request)
        return CatalogVideoListResponseDto(
            items = (returned + returned.takeIf { repeatFirstRecord }.orEmpty())
                .map { CatalogVideoItemDto(id = it, title = it) },
            totalCount = eligible.size,
            offset = request.offset,
            limit = request.limit,
            hasMore = hasMore,
            seed = effective.takeIf { request.sort == "random" }
        )
    }

    /** Without a seed the server hands out one hourly bucket and closes the walk at offset zero. */
    private fun sampleIsOneShot(request: FakeVideoRequest): Boolean = unseededSample && request.offset == 0 && request.sort == "random" && request.seed.isNullOrBlank()

    /** The server keeps its own seed only when it was asked to; otherwise the caller's walk stands. */
    private fun effectiveSeed(request: FakeVideoRequest): String = when {
        request.refresh == true -> "srv-" + md5Hex(request.seed ?: "none").take(12)
        !request.seed.isNullOrBlank() -> request.seed
        else -> "hour-bucket"
    }

    private fun seededOrder(eligible: List<String>, seed: String): List<String> = eligible.sortedWith(compareBy({ md5Hex("$it$seed") }, { it }))

    private fun md5Hex(value: String): String = MessageDigest.getInstance("MD5").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun httpException(code: Int, body: String?): HttpException = HttpException(
        Response.error<Any>(code, (body ?: "").toResponseBody(null))
    )
}

internal fun catalogIds(count: Int, prefix: String = "v"): List<String> = (1..count).map { "$prefix-$it" }

/** Mock of the `sort=latest` contract of a legacy server: a stable list sliced by offset/limit. */
internal fun stubLegacyLatestWalk(api: AdultHubApi, ids: List<String>) {
    coEvery {
        api.getVideos(offset = any(), limit = any(), sort = "latest", direction = "desc")
    } coAnswers {
        val offset = firstArg<Int>()
        val limit = secondArg<Int>()
        CatalogVideoListResponseDto(
            items = ids.drop(offset).take(limit).map { CatalogVideoItemDto(id = it, title = it) },
            totalCount = ids.size,
            offset = offset,
            limit = limit
        )
    }
}
