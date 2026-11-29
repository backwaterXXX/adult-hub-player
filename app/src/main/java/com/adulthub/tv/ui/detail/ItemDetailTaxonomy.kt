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
