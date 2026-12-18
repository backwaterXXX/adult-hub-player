package com.adulthub.tv.ui.components

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.asDrawable
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.network.ImageTokenOriginPolicy
import com.adulthub.tv.data.resolver.PhashEndpointResolver
import org.koin.compose.koinInject

/**
 * Shared artwork policy for catalogue posters on both the TV and the mobile UI.
 *
 * Catalogue artwork is the primary source. The phash thumbnail endpoint is an admin route, so a
 * client token only gets a 401 from it; it is therefore a last resort, used only when there is no
 * artwork or the artwork is a tiny/uniform placeholder. Requests are sized for the target card and
 * carry the bearer token only when the resolver is an approved origin.
 */
@Composable
fun CatalogArtwork(
    imageUrl: String?,
    itemId: String?,
    providerVideoId: String?,
    lowRamMode: Boolean,
    targetWidth: Int,
    targetHeight: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop
) {
    val context = LocalContext.current
    val settingsDataStore: SettingsDataStore = koinInject()
    val clientManager: AdultHubClientManager = koinInject()
    val endpointResolver: PhashEndpointResolver = koinInject()
    val telegramVideoId = providerVideoId?.takeIf { it.isNotBlank() }
        ?: itemId?.takeIf { it.startsWith("telegram:") }?.removePrefix("telegram:")
    var phashThumbnailUrl by remember(itemId) { mutableStateOf<String?>(null) }
    var phashThumbnailFailed by remember(itemId) { mutableStateOf(false) }
    var usePhashThumbnail by remember(itemId, imageUrl) {
        mutableStateOf(imageUrl.isNullOrBlank())
    }

    LaunchedEffect(itemId, telegramVideoId, usePhashThumbnail) {
        val rawId = telegramVideoId ?: return@LaunchedEffect
        if (!usePhashThumbnail || phashThumbnailUrl != null) return@LaunchedEffect
        runCatching {
            val videoId = if (rawId.startsWith("telegram:")) rawId else "telegram:$rawId"
            phashThumbnailUrl = endpointResolver.thumbnailUrlForConfiguredResolver(Uri.encode(videoId))
        }
    }

    val selectedUrl = if (usePhashThumbnail) phashThumbnailUrl else imageUrl
    val imageModel = remember(
        selectedUrl,
        phashThumbnailUrl,
        usePhashThumbnail,
        itemId,
        lowRamMode,
        targetWidth,
        targetHeight
    ) {
        selectedUrl?.takeIf { it.isNotBlank() }?.let { url ->
            ImageRequest.Builder(context)
                .data(url)
                .size(targetWidth, targetHeight)
                .apply {
                    val trustedOrigins = listOf(
                        clientManager.currentServerUrl,
                        settingsDataStore.resolverBaseUrlSnapshot()
                    )
                    clientManager.currentAccessToken
                        ?.takeIf { it.isNotBlank() && ImageTokenOriginPolicy.allows(url, trustedOrigins) }
                        ?.let {
                            httpHeaders(
                                NetworkHeaders.Builder()
                                    .set("Authorization", "Bearer $it")
                                    .build()
                            )
                        }
                }
                .build()
        }
    }

    AsyncImage(
        model = imageModel,
        contentDescription = contentDescription,
        contentScale = contentScale,
        modifier = modifier,
        onSuccess = { state ->
            if (shouldCheckArtworkQuality(usePhashThumbnail, phashThumbnailFailed, telegramVideoId)) {
                usePhashThumbnail = isPoorThumbnail(state.result.image.asDrawable(context.resources))
            }
        },
        onError = {
            if (usePhashThumbnail) {
                phashThumbnailFailed = true
                usePhashThumbnail = false
            } else if (!phashThumbnailFailed && telegramVideoId != null) {
                usePhashThumbnail = true
            }
        }
    )
}

/** The quality probe is only meaningful for a fully loaded primary artwork of a fallback-capable item. */
private fun shouldCheckArtworkQuality(
    usePhashThumbnail: Boolean,
    phashThumbnailFailed: Boolean,
    telegramVideoId: String?
): Boolean = !usePhashThumbnail && !phashThumbnailFailed && telegramVideoId != null
