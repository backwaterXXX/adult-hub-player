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
