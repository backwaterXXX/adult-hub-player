package com.adulthub.tv.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.data.model.DurationFilter
import com.adulthub.tv.data.model.QualityTier
import com.adulthub.tv.ui.components.TvPrimaryButton
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.SurfaceDark
import com.adulthub.tv.ui.theme.TextSecondary

/**
 * The filter controls docked at the right edge of the library tab, as tall as the space the tab has.
 *
 * It is a child of the tab's row rather than an overlay, so the list gives up width for it instead of
 * being drawn under it, and it shares the width, the chrome and the edge rules of the catalog picker
 * that docks in the same slot. Labels, colours and the immediate-apply behaviour are the ones the
 * viewer already knows; what changed is where the panel is and how the D-pad arrives in it.
 */
@Composable
internal fun AllItemsSideFilterPanel(
    state: AllItemsTabState,
    firstFocusRequester: FocusRequester,
    pickerFocusRequesters: Map<CatalogFilter, FocusRequester>,
    onExitDirection: (FocusDirection) -> Boolean,
    onToggleFavorites: () -> Unit,
    onToggleUnwatched: () -> Unit,
    onSelectQuality: (QualityTier) -> Unit,
    onDurationFilterChange: (DurationFilter) -> Unit,
    onOpenPicker: (CatalogFilter) -> Unit,
    focusFirstControl: Boolean = false,
    onFocusFirstServed: () -> Unit = {},
    pickerToFocus: CatalogFilter? = null,
    onPickerFocusServed: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .width(FILTER_PANEL_WIDTH_DP.dp)
            .fillMaxHeight()
            .padding(bottom = 16.dp)
            .background(SurfaceDark, RoundedCornerShape(12.dp))
            .border(2.dp, NeonPink, RoundedCornerShape(12.dp))
            .testTag(FILTER_PANEL_TEST_TAG)
            .focusProperties {
                onExit = {
                    if (onExitDirection(requestedFocusDirection)) {
                        cancelFocusChange()
                    }
                }
            }
            .focusGroup()
            .padding(12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterToggleButton(
            label = stringResource(R.string.library_filter_favorites),
            selected = state.favoritesOnly,
            onClick = onToggleFavorites,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(firstFocusRequester)
                .focusOnAttach(firstFocusRequester, armed = focusFirstControl, onServed = onFocusFirstServed)
        )
        FilterToggleButton(
            label = stringResource(R.string.library_filter_unwatched),
            selected = state.unwatchedOnly,
            onClick = onToggleUnwatched,
            modifier = Modifier.fillMaxWidth()
        )
        QualityFilterSection(state = state, onSelectQuality = onSelectQuality)
        DurationFilterSection(state = state, onDurationFilterChange = onDurationFilterChange)
        CatalogPickerSection(
            state = state,
            pickerFocusRequesters = pickerFocusRequesters,
            pickerToFocus = pickerToFocus,
            onOpenPicker = onOpenPicker,
            onPickerFocusServed = onPickerFocusServed
        )
    }
}

@Composable
private fun QualityFilterSection(
    state: AllItemsTabState,
    onSelectQuality: (QualityTier) -> Unit
) {
    Text(
        text = stringResource(R.string.library_filters_quality_label),
        fontSize = 11.sp,
        color = TextSecondary
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        QualityTier.entries.filter { it != QualityTier.ALL }.forEach { tier ->
            FilterToggleButton(
                label = stringResource(tier.labelRes),
                selected = state.quality == tier,
                onClick = { onSelectQuality(state.quality.toggled(tier)) },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun DurationFilterSection(
    state: AllItemsTabState,
    onDurationFilterChange: (DurationFilter) -> Unit
) {
    Text(
        text = stringResource(
            R.string.library_filter_duration,
            stringResource(state.durationFilter.labelRes)
        ),
        fontSize = 11.sp,
        color = TextSecondary
    )
    DurationFilter.entries.chunked(2).forEach { pair ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            pair.forEach { filter ->
                FilterToggleButton(
                    label = stringResource(filter.labelRes),
                    selected = state.durationFilter == filter,
                    onClick = { onDurationFilterChange(filter) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun CatalogPickerSection(
    state: AllItemsTabState,
    pickerFocusRequesters: Map<CatalogFilter, FocusRequester>,
    pickerToFocus: CatalogFilter?,
    onOpenPicker: (CatalogFilter) -> Unit,
    onPickerFocusServed: () -> Unit
) {
    val allLabel = stringResource(R.string.library_filter_all)
    listOf(
        Triple(CatalogFilter.GENRE, R.string.library_filter_genre, state.selectedGenre?.name),
        Triple(CatalogFilter.STUDIO, R.string.library_filter_studio, state.selectedStudio?.name),
        Triple(CatalogFilter.PERFORMER, R.string.library_filter_performer, state.selectedPerformer?.name)
    ).forEach { (picker, labelRes, selectedName) ->
        val pickerRequester = pickerFocusRequesters.getValue(picker)
        TvSecondaryButton(
            onClick = { onOpenPicker(picker) },
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .focusRequester(pickerRequester)
                .focusOnAttach(
                    pickerRequester,
                    armed = pickerToFocus == picker,
                    onServed = onPickerFocusServed
                )
        ) {
            Text(stringResource(labelRes, selectedName ?: allLabel), fontSize = 12.sp)
        }
    }
}

@Composable
private fun FilterToggleButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focusRequester = remember { FocusRequester() }
    var isFocused by remember { mutableStateOf(false) }
    var restoreFocusAfterToggle by remember { mutableStateOf(false) }
    var previousSelected by remember { mutableStateOf(selected) }
    LaunchedEffect(selected, isFocused) {
        if (selected != previousSelected) {
            previousSelected = selected
            if (restoreFocusAfterToggle) {
                restoreFocusAfterToggle = false
                runCatching { focusRequester.requestFocus() }
            }
        } else if (!isFocused) {
            restoreFocusAfterToggle = false
        }
    }
    val buttonModifier = modifier
        .height(34.dp)
        .focusRequester(focusRequester)
        .onFocusChanged { isFocused = it.isFocused }
    val handleClick: () -> Unit = {
        if (isFocused) restoreFocusAfterToggle = true
        onClick()
    }
    if (selected) {
        TvPrimaryButton(onClick = handleClick, modifier = buttonModifier) {
            Text(text = label, fontSize = 12.sp)
        }
    } else {
        TvSecondaryButton(onClick = handleClick, modifier = buttonModifier) {
            Text(text = label, fontSize = 12.sp)
        }
    }
}
