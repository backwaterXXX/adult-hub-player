package com.adulthub.tv.ui.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.adulthub.tv.R
import com.adulthub.tv.data.model.TvItem
import com.adulthub.tv.ui.auth.AuthViewModel
import com.adulthub.tv.ui.components.CatalogArtwork
import com.adulthub.tv.ui.components.LocalLowRamMode
import com.adulthub.tv.ui.components.LocalNetworkPermission
import com.adulthub.tv.ui.components.LocalPlaybackActivatePrewarm
import com.adulthub.tv.ui.components.ThumbnailQualityConfig
import com.adulthub.tv.ui.components.rememberSyncedTextFieldState
import com.adulthub.tv.ui.theme.NeonPink

@Composable
fun MobilePage(
    title: String,
    subtitle: String? = null,
    horizontalPadding: Dp = 18.dp,
    verticalPadding: Dp = 12.dp,
    contentGap: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit = {}
) {
    Column(Modifier.fillMaxSize().padding(horizontal = horizontalPadding, vertical = verticalPadding)) {
        Text(title, style = MaterialTheme.typography.headlineMedium, color = NeonPink)
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(contentGap))
        content()
    }
}

@Composable
internal fun MobileError(text: String?, onRetry: (() -> Unit)? = null) {
    if (text != null) {
        Text(text, color = MaterialTheme.colorScheme.error)
        if (onRetry != null) {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
        }
    }
}

@Composable
internal fun MobileMediaPosterCard(
    title: String,
    imageUrl: String?,
    itemId: String? = null,
    providerVideoId: String? = null,
    onClick: () -> Unit
) {
    val lowRamMode = LocalLowRamMode.current
    // Same activation hint as the TV MovieCard: the click is the dependable
    // prewarm signal, and video-less cards (persons) pass no itemId.
    val onMovieActivated = LocalPlaybackActivatePrewarm.current
    Card(
        Modifier.width(142.dp).height(196.dp).clickable(onClick = {
            if (itemId != null) {
                onMovieActivated(TvItem(id = itemId, title = title, providerVideoId = providerVideoId))
            }
            onClick()
        }),
        shape = RoundedCornerShape(14.dp)
    ) {
        Box(Modifier.fillMaxSize().background(Color(0xFF202027))) {
            CatalogArtwork(
                imageUrl = imageUrl,
                itemId = itemId,
                providerVideoId = providerVideoId,
                lowRamMode = lowRamMode,
                targetWidth = ThumbnailQualityConfig.mobilePosterTargetWidth(lowRamMode),
                targetHeight = ThumbnailQualityConfig.mobilePosterTargetHeight(lowRamMode),
                contentDescription = title,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .92f))))
                    .padding(horizontal = 10.dp, vertical = 10.dp)
            ) {
                Text(title, color = Color.White, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun MobileCatalogTile(title: String, subtitle: String?, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().height(112.dp).clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF24242D))
    ) {
        Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.Center) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(5.dp))
                Text(subtitle, style = MaterialTheme.typography.labelMedium, color = NeonPink)
            }
        }
    }
}

@Composable
internal fun MobileMediaCard(
    title: String,
    imageUrl: String?,
    itemId: String? = null,
    providerVideoId: String? = null,
    onClick: () -> Unit
) {
    val onMovieActivated = LocalPlaybackActivatePrewarm.current
    Card(
        Modifier.fillMaxWidth().heightIn(min = 96.dp).clickable(onClick = {
            if (itemId != null) {
                onMovieActivated(TvItem(id = itemId, title = title, providerVideoId = providerVideoId))
            }
            onClick()
        })
    ) {
        Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AsyncImage(model = imageUrl, contentDescription = title, modifier = Modifier.size(width = 68.dp, height = 88.dp))
            Text(title, Modifier.weight(1f).padding(top = 8.dp), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
fun MobileServerScreen(vm: AuthViewModel) {
    val state by vm.serverState.collectAsStateWithLifecycle()
    var url by remember(state.serverUrl) { mutableStateOf(state.serverUrl) }
    val localNetwork = LocalNetworkPermission.current
    MobilePage(stringResource(R.string.server_title), stringResource(R.string.mobile_server_subtitle)) {
        OutlinedTextField(
            value = url,
            onValueChange = {
                url = it
                vm.onServerUrlChanged(it)
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.mobile_server_url_label)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Go),
            singleLine = true
        )
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = { localNetwork.ensureGranted(url) { vm.connectServer(url) } },
            enabled = !state.isConnecting,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) {
            Text(if (state.isConnecting) stringResource(R.string.mobile_connecting) else stringResource(R.string.action_connect))
        }
        if (state.isDiscovering) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.discoveredServers.forEach { server ->
            TextButton(onClick = { localNetwork.ensureGranted(server.url) { vm.connectServer(server.url) } }) {
                Text(server.name)
            }
        }
        MobileError(state.errorMessage)
        if (state.errorMessage != null) {
            TextButton(
                onClick = {
                    if (state.sessionRestoreFailed) {
                        vm.retrySavedSession()
                    } else {
                        localNetwork.ensureGranted(url) { vm.connectServer(url) }
                    }
                },
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(if (state.sessionRestoreFailed) stringResource(R.string.mobile_retry_saved_session) else stringResource(R.string.action_retry))
            }
        }
        state.pendingHttpConsentUrl?.let { host ->
            AlertDialog(
                onDismissRequest = vm::dismissHttpConsent,
                title = { Text(stringResource(R.string.mobile_http_consent_title)) },
                text = { Text(stringResource(R.string.mobile_http_consent_message, host)) },
                confirmButton = { TextButton(onClick = vm::confirmHttpConsent) { Text(stringResource(R.string.mobile_allow)) } },
                dismissButton = { TextButton(onClick = vm::dismissHttpConsent) { Text(stringResource(R.string.action_cancel)) } }
            )
        }
    }
}

@Composable
fun MobileLoginScreen(vm: AuthViewModel, onBack: () -> Unit) {
    val state by vm.loginState.collectAsStateWithLifecycle()
    val localNetwork = LocalNetworkPermission.current
    MobilePage(stringResource(R.string.mobile_login_title), state.serverUrl) {
        OutlinedTextField(state.username, vm::onUsernameChanged, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.login_username_label)) }, singleLine = true)
        Spacer(Modifier.height(10.dp))
        OutlinedSecureTextField(
            state = rememberSyncedTextFieldState(state.password, vm::onPasswordChanged),
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.login_password_label)) },
            textObfuscationMode = TextObfuscationMode.Hidden
        )
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = { localNetwork.ensureGranted(state.serverUrl) { vm.signIn() } },
            enabled = !state.isSigningIn,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) {
            Text(if (state.isSigningIn) stringResource(R.string.login_signing_in) else stringResource(R.string.mobile_login_title))
        }
        TextButton(onClick = onBack) { Text(stringResource(R.string.mobile_change_server)) }
        MobileError(state.errorMessage)
    }
}

@Composable
fun MobileQuickConnectScreen(vm: AuthViewModel, onBack: () -> Unit) {
    val state by vm.quickConnectState.collectAsStateWithLifecycle()

    // Leaving the screen by the system Back or by a navigation event must end the
    // pairing too, otherwise an approval that arrives later still signs the device in.
    DisposableEffect(Unit) {
        onDispose { vm.stopQuickConnect() }
    }

    MobilePage(stringResource(R.string.quick_connect_title), stringResource(R.string.mobile_quick_connect_subtitle)) {
        Text(state.code.ifBlank { stringResource(R.string.mobile_preparing_code) }, style = MaterialTheme.typography.displayMedium, color = NeonPink)
        Text(state.serverUrl)
        if (state.isPolling) LinearProgressIndicator(Modifier.fillMaxWidth())
        MobileError(state.errorMessage)
        if (state.isExpired) Text(stringResource(R.string.mobile_code_expired))
        OutlinedButton(
            onClick = {
                vm.stopQuickConnect()
                onBack()
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) {
            Text(stringResource(R.string.action_cancel))
        }
    }
}

@Composable
fun MobileLibrarySelectScreen(vm: AuthViewModel) {
    val state by vm.libraryState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadLibraries() }
    MobilePage(stringResource(R.string.mobile_library_select_title), stringResource(R.string.mobile_library_select_subtitle)) {
        if (state.isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.libraries.forEach { library ->
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { vm.selectLibrary(library) }) {
                Text(library.name, Modifier.padding(18.dp))
            }
        }
        MobileError(state.errorMessage)
    }
}
