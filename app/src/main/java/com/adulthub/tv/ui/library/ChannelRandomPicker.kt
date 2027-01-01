package com.adulthub.tv.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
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
    val guard = remember(channel.id) { RandomDrawGuard() }
    var unwatchedOnly by remember { mutableStateOf(false) }
    val selected = remember(duration, excludedTags) { mutableStateOf<TvItem?>(null) }
    val drawing = remember(duration, excludedTags) { mutableStateOf(false) }
    val message = remember(duration, excludedTags) { mutableStateOf<Int?>(null) }
    val movie = selected.value

    // The state above is rebuilt from the active filters while a request for the previous ones can
    // still be on its way, so leaving a filter set has to retire that request too.
    DisposableEffect(channel.id, duration, excludedTags) {
        onDispose { guard.invalidate() }
    }

    Row(
        modifier = Modifier.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TvSecondaryButton(
            enabled = !drawing.value,
            onClick = {
                guard.invalidate()
                unwatchedOnly = !unwatchedOnly
                selected.value = null
                drawing.value = false
                message.value = null
            }
        ) {
            Text(stringResource(if (unwatchedOnly) R.string.shuffle_unwatched else R.string.shuffle_watched_and_unwatched))
        }
        TvSecondaryButton(
            enabled = !drawing.value,
            onClick = {
                drawing.value = true
                message.value = null
                guard.begin { token ->
                    scope.launch {
                        applyDraw(guard, token, repository, channel, duration, unwatchedOnly, movie, excludedTags, selected, message, drawing)
                    }
                }
            }
        ) {
            Text(stringResource(drawLabel(drawing.value, movie)))
        }
        if (movie != null) {
            TvPrimaryButton(onClick = { onPlay(movie) }, enabled = !drawing.value) {
                Text(stringResource(R.string.library_action_play))
            }
            Text(movie.title, modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        message.value?.let { Text(stringResource(it)) }
    }
}

/** The button reads as a running draw, then as a re-draw once a film is on screen. */
private fun drawLabel(drawing: Boolean, movie: TvItem?): Int = when {
    drawing -> R.string.library_draw_loading
    movie != null -> R.string.library_draw_another
    else -> R.string.library_draw_video
}

/**
 * Publishes one channel draw, provided the filters it started with are still the ones on screen. An
 * answer of a superseded run is dropped: it belongs to a duration or a label filter nobody chose.
 */
private suspend fun applyDraw(
    guard: RandomDrawGuard,
    token: Long,
    repository: LibraryRepository,
    channel: TvChannel,
    duration: DurationFilter,
    unwatchedOnly: Boolean,
    previous: TvItem?,
    excludedTags: Set<String>,
    selected: MutableState<TvItem?>,
    message: MutableState<Int?>,
    drawing: MutableState<Boolean>
) {
    val draw = repository.drawChannelVideo(
        channel.id,
        duration.minDurationSeconds,
        duration.maxDurationSeconds,
        unwatchedOnly,
        previous?.id,
        excludedTags
    )
    if (guard.isCurrent(token)) {
        if (draw.isSuccess) {
            val match = draw.getOrNull()
            if (match == null) message.value = R.string.library_draw_empty else selected.value = match
        } else {
            message.value = R.string.library_draw_failed
        }
        drawing.value = false
    }
}
