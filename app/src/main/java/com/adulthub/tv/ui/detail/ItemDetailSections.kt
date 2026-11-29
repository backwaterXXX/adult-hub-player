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

@Composable
internal fun ItemDetailHeroBackdrop(
    item: TvItem,
    backdropUrl: String,
    settingsDataStore: SettingsDataStore,
    clientManager: AdultHubClientManager,
    onNavigateBack: () -> Unit
) {
    val context = LocalContext.current
    var phashThumbnailUrl by remember(item.id) { mutableStateOf<String?>(null) }
    var usePhashBackdrop by remember(item.id) { mutableStateOf(false) }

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
                    val configured = settingsDataStore.getResolverBaseUrl().trimEnd('/')
                    val base = settingsDataStore.requireAllowedServiceUrl(configured).normalized.trimEnd('/')
                    val videoId = if (rawId.startsWith("telegram:")) rawId else "telegram:$rawId"
                    phashThumbnailUrl = "$base/admin/api/v2/video-phash/thumbnail?video_id=${Uri.encode(videoId)}"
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
                    clientManager.currentAccessToken
                        ?.takeIf { it.isNotBlank() }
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

@Composable
internal fun ItemDetailActionRow(
    item: TvItem,
    isFavorite: Boolean,
    onPlay: () -> Unit,
    onResume: () -> Unit,
    onPlayRandom: () -> Unit,
    onPlayRandomContextual: (ShuffleContextMode) -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleWatched: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TvPrimaryButton(
            onClick = onPlay,
            modifier = Modifier.height(44.dp)
        ) {
            Text(text = stringResource(R.string.library_action_play), fontWeight = FontWeight.Bold)
        }

        val resumeMs = item.playbackPositionTicks / 10_000L
        val durationMs = item.runtimeTicks?.div(10_000L)
            ?: ((item.runtimeMinutes ?: 0) * 60_000L)
        val canResume = resumeMs > 15_000L &&
            (durationMs <= 0L || resumeMs < durationMs - 30_000L)
        if (canResume) {
            val pct = (item.progressFraction * 100).toInt()
            TvSecondaryButton(
                onClick = onResume,
                modifier = Modifier.height(44.dp)
            ) {
                Text(text = stringResource(R.string.library_resume_percent, pct))
            }
        }

        TvSecondaryButton(
            onClick = onPlayRandom,
            modifier = Modifier.height(44.dp)
        ) {
            Text(text = stringResource(R.string.library_random_movie))
        }

        val hasActors = item.people.any { it.type == "Actor" || it.type == null }
        if (!item.isTelegram && hasActors) {
            TvSecondaryButton(
                onClick = { onPlayRandomContextual(ShuffleContextMode.SAME_PERFORMER) },
                modifier = Modifier.height(44.dp)
            ) {
                Text(text = stringResource(R.string.shuffle_same_performer))
            }
        }

        if (!item.isTelegram && item.genres.isNotEmpty()) {
            TvSecondaryButton(
                onClick = { onPlayRandomContextual(ShuffleContextMode.SAME_CATEGORY) },
                modifier = Modifier.height(44.dp)
            ) {
                Text(text = stringResource(R.string.shuffle_same_category))
            }
        }

        if (!item.isTelegram) {
            val favText = if (isFavorite) {
                stringResource(R.string.library_favorited)
            } else {
                stringResource(R.string.library_add_to_favorites)
            }
            TvSecondaryButton(
                onClick = onToggleFavorite,
                modifier = Modifier.height(44.dp)
            ) {
                Text(text = favText)
            }
        }

        val watchedText = if (item.isPlayed) {
            stringResource(R.string.library_watched)
        } else {
            stringResource(R.string.library_mark_watched)
        }
        TvSecondaryButton(
            onClick = onToggleWatched,
            modifier = Modifier.height(44.dp)
        ) {
            Text(text = watchedText)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ItemDetailTaxonomyChips(
    genres: List<String>,
    tags: List<String>,
    onTagSelected: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 8.dp)
    ) {
        if (genres.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.focusRestorer().padding(bottom = 8.dp),
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(genres, key = { index, genre -> "genre_${genre}_$index" }) { _, genre ->
                    TvFilterChip(
                        text = genre,
                        borderColor = NeonPink,
                        onClick = { onTagSelected(genre) }
                    )
                }
            }
        }

        if (tags.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.focusRestorer(),
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(tags, key = { index, tag -> "tag_${tag}_$index" }) { _, tag ->
                    TvFilterChip(
                        text = "#$tag",
                        borderColor = NeonPink,
                        onClick = { onTagSelected(tag) }
                    )
                }
            }
        }
    }
}

@Composable
internal fun ItemDetailOverviewSection(overview: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 12.dp)
    ) {
        Text(
            text = stringResource(R.string.library_overview),
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = overview,
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary,
            lineHeight = 22.sp,
            modifier = Modifier.fillMaxWidth(0.8f)
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ItemDetailCastSection(
    castActors: List<TvPersonRole>,
    getPersonImageUrl: (String) -> String,
    onPersonClick: (TvPersonRole) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
    ) {
        Text(
            text = stringResource(R.string.library_cast),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 48.dp, vertical = 6.dp)
        )

        LazyRow(
            modifier = Modifier.focusRestorer(),
            contentPadding = PaddingValues(horizontal = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            itemsIndexed(castActors, key = { index, role -> "person_${role.id}_$index" }) { _, role ->
                val person = TvPerson(
                    id = role.id,
                    name = role.name,
                    primaryImageTag = role.primaryImageTag
                )
                PersonCard(
                    person = person,
                    imageUrl = getPersonImageUrl(role.id),
                    onClick = { onPersonClick(role) }
                )
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ItemDetailSimilarSection(
    similarItems: List<TvItem>,
    getItemImageUrl: (TvItem) -> String,
    onItemClick: (TvItem) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
    ) {
        Text(
            text = stringResource(R.string.library_similar_scenes),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 48.dp, vertical = 6.dp)
        )

        LazyRow(
            modifier = Modifier.focusRestorer(),
            contentPadding = PaddingValues(horizontal = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            items(similarItems, key = { it.id }) { similarItem ->
                MovieCard(
                    item = similarItem,
                    imageUrl = getItemImageUrl(similarItem),
                    onClick = { onItemClick(similarItem) }
                )
            }
        }
    }
}

@Composable
internal fun ItemDetailTagActionDialog(
    tag: String,
    onDismiss: () -> Unit,
    onSearchTag: (String) -> Unit,
    onExcludeTag: (String) -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.85f)
                .widthIn(max = 560.dp)
                .background(SurfaceDark, RoundedCornerShape(18.dp))
                .padding(28.dp)
        ) {
            Text(
                text = stringResource(R.string.tag_options_title, tag),
                style = MaterialTheme.typography.headlineSmall,
                color = NeonPink
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.library_tag_action_prompt),
                style = MaterialTheme.typography.bodyLarge,
                color = TextSecondary
            )
            Spacer(Modifier.height(24.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TvSecondaryButton(
                    onClick = onDismiss,
                    modifier = Modifier.height(40.dp)
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
                TvSecondaryButton(
                    onClick = { onSearchTag(tag) },
                    modifier = Modifier.height(40.dp)
                ) {
                    Text(stringResource(R.string.action_search_tag))
                }
                TvPrimaryButton(
                    onClick = { onExcludeTag(tag) },
                    modifier = Modifier.height(40.dp)
                ) {
                    Text(stringResource(R.string.action_exclude_tag))
                }
            }
        }
    }
}

@Composable
private fun TvFilterChip(
    text: String,
    borderColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    OutlinedButton(
        onClick = onClick,
        interactionSource = interactionSource,
        colors = OutlinedButtonDefaults.colors(
            containerColor = if (isFocused) SurfaceDark else Color.White.copy(alpha = 0.08f),
            focusedContainerColor = SurfaceDark,
            contentColor = Color.White,
            focusedContentColor = Color.White
        ),
        border = OutlinedButtonDefaults.border(
            border = Border(
                border = BorderStroke(
                    1.dp,
                    if (isFocused) borderColor else borderColor.copy(alpha = 0.4f)
                )
            ),
            focusedBorder = Border(
                border = BorderStroke(2.5.dp, borderColor)
            )
        ),
        shape = OutlinedButtonDefaults.shape(RoundedCornerShape(8.dp)),
        modifier = modifier.height(34.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (isFocused) FontWeight.Bold else FontWeight.SemiBold,
            color = if (isFocused) borderColor else Color.White
        )
    }
}
