package com.adulthub.tv.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Ties a draw to the filter set it started with. Leaving that set invalidates the run, so an answer
 * that arrives afterwards is dropped instead of replacing the sample on screen or clearing the
 * spinner of a draw that is still current.
 */
internal class RandomDrawGuard {
    private var generation = 0L
    private var job: Job? = null

    /** Cancels the running draw and starts [start] with the token its answer has to come back with. */
    fun begin(start: (Long) -> Job): Long {
        job?.cancel()
        generation += 1
        val token = generation
        job = start(token)
        return token
    }

    /** Drops the running draw: whatever it answers belongs to filters nobody chose anymore. */
    fun invalidate() {
        job?.cancel()
        job = null
        generation += 1
    }

    fun isCurrent(token: Long): Boolean = token == generation
}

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
    var selected by remember(duration, excludedTags) { mutableStateOf<TvItem?>(null) }
    var drawing by remember(duration, excludedTags) { mutableStateOf(false) }
    var message by remember(duration, excludedTags) { mutableStateOf<Int?>(null) }
    val movie = selected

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
            enabled = !drawing,
            onClick = {
                guard.invalidate()
                unwatchedOnly = !unwatchedOnly
                selected = null
                drawing = false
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
                guard.begin { token ->
                    scope.launch {
                        repository.drawChannelVideo(
                            channel.id,
                            duration.minDurationSeconds,
                            duration.maxDurationSeconds,
                            unwatchedOnly,
                            movie?.id,
                            excludedTags
                        ).fold(
                            onSuccess = { match ->
                                if (guard.isCurrent(token)) {
                                    if (match != null) {
                                        selected = match
                                    } else {
                                        message = R.string.library_draw_empty
                                    }
                                }
                            },
                            onFailure = { if (guard.isCurrent(token)) message = R.string.library_draw_failed }
                        )
                        if (guard.isCurrent(token)) drawing = false
                    }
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
