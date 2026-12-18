package com.adulthub.tv.ui.detail

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Border
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.OutlinedButtonDefaults
import androidx.tv.material3.Text
import coil3.asDrawable
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import com.adulthub.tv.R
import com.adulthub.tv.data.api.AdultHubClientManager
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.ShuffleContextMode
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.model.TvPerson
import com.adulthub.tv.data.model.TvPersonRole
import com.adulthub.tv.data.network.ImageTokenOriginPolicy
import com.adulthub.tv.data.resolver.PhashEndpointResolver
import com.adulthub.tv.ui.components.MovieCard
import com.adulthub.tv.ui.components.PersonCard
import com.adulthub.tv.ui.components.TvPrimaryButton
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.components.formattedDurationLabel
import com.adulthub.tv.ui.components.isPoorThumbnail
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.OledBlack
import com.adulthub.tv.ui.theme.SurfaceDark
import com.adulthub.tv.ui.theme.TextPrimary
import com.adulthub.tv.ui.theme.TextSecondary
import org.koin.compose.koinInject

@Composable
internal fun ItemDetailHeroBackdrop(
    item: TvItem,
    backdropUrl: String,
    settingsDataStore: SettingsDataStore,
    clientManager: AdultHubClientManager,
    onNavigateBack: () -> Unit
) {
    val context = LocalContext.current
    val endpointResolver: PhashEndpointResolver = koinInject()
    var phashThumbnailUrl by remember(item.id) { mutableStateOf<String?>(null) }
    var usePhashBackdrop by remember(item.id, backdropUrl) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(380.dp)
    ) {
        LaunchedEffect(item.id, item.providerVideoId) {
            val rawId = item.providerVideoId?.takeIf { it.isNotBlank() }
                ?: item.id.takeIf { it.startsWith("telegram:") }?.removePrefix("telegram:")
            if (rawId != null) {
                runCatching {
                    val videoId = if (rawId.startsWith("telegram:")) rawId else "telegram:$rawId"
                    phashThumbnailUrl = endpointResolver.thumbnailUrlForConfiguredResolver(Uri.encode(videoId))
                }
            }
        }
        val selectedBackdropUrl = if (usePhashBackdrop || backdropUrl.isBlank()) {
            phashThumbnailUrl
        } else {
            backdropUrl
        }
        val backdropRequest = remember(selectedBackdropUrl, item.id) {
            selectedBackdropUrl?.let { url ->
                ImageRequest.Builder(context).data(url).apply {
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
                }.build()
            }
        }
        if (backdropRequest != null) {
            AsyncImage(
                model = backdropRequest,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { result ->
                    if (!usePhashBackdrop && backdropUrl.isNotBlank()) {
                        usePhashBackdrop = isPoorThumbnail(result.result.image.asDrawable(context.resources))
                    }
                },
                onError = {
                    if (phashThumbnailUrl != null) usePhashBackdrop = true
                }
            )
        }

        // Gradient fade from transparent at top to OledBlack at bottom
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Black.copy(alpha = 0.3f),
                            Color.Black.copy(alpha = 0.6f),
                            OledBlack
                        ),
                        startY = 0f,
                        endY = Float.POSITIVE_INFINITY
                    )
                )
        )

        // Top Back Button
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 48.dp, top = 24.dp)
        ) {
            TvSecondaryButton(
                onClick = onNavigateBack,
                modifier = Modifier.height(38.dp)
            ) {
                Text(text = stringResource(R.string.action_back), fontSize = 13.sp)
            }
        }

        // Content overlay inside backdrop lower area
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 48.dp, vertical = 16.dp)
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.displaySmall,
                color = TextPrimary,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(6.dp))

            val durationText = formattedDurationLabel(item)
            val meta = remember(item, durationText) { buildItemMetaLine(item, durationText) }
            if (meta.isNotBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodyLarge,
                        color = TextSecondary
                    )
                }
            }
        }
    }
}

private fun buildItemMetaLine(item: TvItem, durationText: String): String = buildString {
    item.year?.let { append("$it") }
    if (durationText.isNotBlank()) {
        if (isNotEmpty()) append(" • ")
        append(durationText)
    }
    val studio = item.studios.firstOrNull()
    if (!studio.isNullOrBlank()) {
        if (isNotEmpty()) append(" • ")
        append(studio)
    }
    val channelName = item.channelName
    if (!channelName.isNullOrBlank() && !channelName.equals(studio, ignoreCase = true)) {
        if (isNotEmpty()) append(" • ")
        append(channelName)
    }
}
