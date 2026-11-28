package com.adulthub.tv.ui.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.adulthub.tv.R
import com.adulthub.tv.ui.components.ErrorMessage
import com.adulthub.tv.ui.components.LoadingIndicator
import com.adulthub.tv.ui.components.TvSecondaryButton
import com.adulthub.tv.ui.theme.NeonPink
import com.adulthub.tv.ui.theme.OledBlack
import com.adulthub.tv.ui.theme.TextPrimary
import com.adulthub.tv.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun SearchScreen(
    onNavigateBack: () -> Unit,
    onNavigateToItemDetail: (itemId: String) -> Unit,
    onNavigateToPersonDetail: (personId: String, personName: String) -> Unit,
    modifier: Modifier = Modifier,
    initialQuery: String? = null,
    onNavigateToPlayer: (itemId: String) -> Unit = {},
    isCurrentDestination: Boolean = true,
    viewModel: SearchViewModel = koinViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val searchInputFocusRequester = remember { FocusRequester() }
    val resultsFocusRequester = remember { FocusRequester() }
    var hasBeenCurrentDestination by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(initialQuery) {
        if (!initialQuery.isNullOrBlank()) {
            viewModel.onQueryChanged(initialQuery)
        }
    }

    LaunchedEffect(isCurrentDestination) {
        if (isCurrentDestination) {
            if (hasBeenCurrentDestination) {
                delay(100L)
                val restored = runCatching { resultsFocusRequester.restoreFocusedChild() }.getOrDefault(false)
                if (!restored) runCatching { searchInputFocusRequester.requestFocus() }
            } else {
                delay(100L)
                runCatching { searchInputFocusRequester.requestFocus() }
            }
            hasBeenCurrentDestination = true
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(OledBlack)
            .padding(top = 28.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SearchInputField(
                value = uiState.query,
                onValueChange = { viewModel.onQueryChanged(it) },
                focusRequester = searchInputFocusRequester,
                modifier = Modifier.weight(1f)
            )

            Spacer(modifier = Modifier.width(16.dp))

            if (uiState.query.isNotBlank()) {
                TvSecondaryButton(
                    onClick = { viewModel.clearQuery() },
                    modifier = Modifier.height(48.dp)
                ) {
                    Text(stringResource(R.string.action_confirm_clear), fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.width(12.dp))
            }

            TvSecondaryButton(
                onClick = onNavigateBack,
                modifier = Modifier.height(48.dp)
            ) {
                Text(stringResource(R.string.action_back), fontWeight = FontWeight.SemiBold)
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        when {
            uiState.isSearching && uiState.movies.isEmpty() && uiState.actors.isEmpty() && uiState.channelVideos.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    LoadingIndicator(message = stringResource(R.string.library_searching_for, uiState.query))
                }
            }

            uiState.errorMessage != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    ErrorMessage(
                        message = uiState.errorMessage ?: stringResource(R.string.library_search_failed),
                        onRetry = { viewModel.retry() },
                        modifier = Modifier.fillMaxWidth(0.5f)
                    )
                }
            }

            uiState.query.isBlank() -> {
                SearchIdleContent(
                    recentQueries = uiState.recentQueries,
                    onSelectRecent = { viewModel.onQueryChanged(it) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }

            uiState.hasSearched && uiState.movies.isEmpty() && uiState.actors.isEmpty() && uiState.channelVideos.isEmpty() -> {
                SearchNoResultsContent(
                    query = uiState.query,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }

            else -> {
                SearchResultsList(
                    uiState = uiState,
                    onLoadMoreMovies = { viewModel.loadMoreMovies() },
                    resolverBaseUrl = uiState.resolverBaseUrl,
                    resultsFocusRequester = resultsFocusRequester,
                    onNavigateToItemDetail = { id ->
                        runCatching { resultsFocusRequester.saveFocusedChild() }
                        onNavigateToItemDetail(id)
                    },
                    onNavigateToPersonDetail = { id, name ->
                        runCatching { resultsFocusRequester.saveFocusedChild() }
                        onNavigateToPersonDetail(id, name)
                    },
                    onNavigateToPlayer = { id ->
                        runCatching { resultsFocusRequester.saveFocusedChild() }
                        onNavigateToPlayer(id)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }
        }
    }
}

@Composable
private fun SearchIdleContent(
    recentQueries: List<String>,
    onSelectRecent: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 48.dp)
        ) {
            Text(
                text = stringResource(R.string.library_search_title),
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.library_search_subtitle),
                style = MaterialTheme.typography.bodyMedium.copy(color = TextSecondary)
            )
            if (recentQueries.isNotEmpty()) {
                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = stringResource(R.string.library_recent_searches),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = NeonPink
                    )
                )
                Spacer(modifier = Modifier.height(12.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(items = recentQueries, key = { it }) { recentQuery ->
                        TvSecondaryButton(
                            onClick = { onSelectRecent(recentQuery) },
                            modifier = Modifier.height(36.dp)
                        ) {
                            Text(recentQuery, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchNoResultsContent(
    query: String,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.library_no_results_found),
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.library_no_results_for_query, query),
                style = MaterialTheme.typography.bodyMedium.copy(color = TextSecondary)
            )
        }
    }
}
