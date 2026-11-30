package com.adulthub.tv.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.TvChannel
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.ui.components.TvPrimaryButton
import com.adulthub.tv.ui.components.TvSecondaryButton
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
internal fun ChannelRandomPicker(
    channel: TvChannel,
    duration: DurationFilter,
    excludedTags: Set<String>,
    onPlay: (TvItem) -> Unit,
    repository: LibraryRepository = koinInject()
) {
    val scope = rememberCoroutineScope()
    var unwatchedOnly by remember { mutableStateOf(false) }
    var selected by remember(duration, excludedTags) { mutableStateOf<TvItem?>(null) }
    var drawing by remember(duration, excludedTags) { mutableStateOf(false) }
    var message by remember(duration, excludedTags) { mutableStateOf<Int?>(null) }
    val movie = selected

    Row(
        modifier = Modifier.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TvSecondaryButton(
            enabled = !drawing,
            onClick = {
                unwatchedOnly = !unwatchedOnly
                selected = null
                message = null
            }
        ) {
            Text(stringResource(if (unwatchedOnly) R.string.shuffle_unwatched else R.string.shuffle_watched_and_unwatched))
        }
        TvSecondaryButton(
            enabled = !drawing,
            onClick = {
                drawing = true
                message = null
                scope.launch {
                    repository.drawChannelVideo(
                        channel.id,
                        duration.minMinutes?.takeIf { it > 0 }?.times(60),
                        duration.maxMinutes?.times(60),
                        unwatchedOnly,
                        movie?.id,
                        excludedTags
                    ).fold(
                        onSuccess = { match ->
                            if (match != null) {
                                selected = match
                            } else {
                                message = R.string.library_draw_empty
                            }
                        },
                        onFailure = { message = R.string.library_draw_failed }
                    )
                    drawing = false
                }
            }
        ) {
            val label = when {
                drawing -> R.string.library_draw_loading
                movie != null -> R.string.library_draw_another
                else -> R.string.library_draw_video
            }
            Text(stringResource(label))
        }
        if (movie != null) {
            TvPrimaryButton(onClick = { onPlay(movie) }, enabled = !drawing) {
                Text(stringResource(R.string.library_action_play))
            }
            Text(movie.title, modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        message?.let { Text(stringResource(it)) }
    }
}
