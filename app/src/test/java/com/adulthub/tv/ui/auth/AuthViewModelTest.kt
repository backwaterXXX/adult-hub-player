package com.adulthub.tv.ui.auth

import android.app.Application
import com.adulthub.tv.R
import com.adulthub.tv.data.local.SettingsDataStore
import com.adulthub.tv.data.model.AuthState
import com.adulthub.tv.data.model.ServerInfo
import com.adulthub.tv.data.repository.AuthRepository
import com.adulthub.tv.data.repository.LibraryRepository
import com.adulthub.tv.data.repository.QuickConnectInitResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuthViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val authRepository: AuthRepository = mockk(relaxed = true)
    private val libraryRepository: LibraryRepository = mockk(relaxed = true)
    private val settingsDataStore: SettingsDataStore = mockk(relaxed = true)
    private val context: Application = mockk(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { authRepository.discoverServers() } returns emptyFlow()
        every { authRepository.sessionRejections } returns emptyFlow()
    }

    @After
    fun tearDown() {
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun `restore navigation event remains available to a late collector`() = runTest(dispatcher) {
        coEvery { authRepository.restoreSession() } returns AuthState.NotAuthenticated

        val viewModel = AuthViewModel(authRepository, libraryRepository, settingsDataStore, context = context)
        advanceUntilIdle()

        assertEquals(AuthNavEvent.NavigateToServer, viewModel.navEvents.first())
    }

    @Test
    fun `a rejected Jellyfin session returns to the server screen with an explanation`() = runTest(dispatcher) {
        val rejections = MutableSharedFlow<String>(extraBufferCapacity = 1)
        every { authRepository.sessionRejections } returns rejections
        coEvery { authRepository.restoreSession() } returns AuthState.NotAuthenticated
        coEvery { authRepository.handleRejectedSession("rejected-token") } returns AuthState.Authenticated(
            serverUrl = "https://jf.example.com",
            userId = "user-123",
            accessToken = "rejected-token",
            username = "admin",
            serverName = "Main Jellyfin"
        )
        every { context.getString(R.string.auth_session_rejected) } returns "Session rejected"

        val viewModel = AuthViewModel(authRepository, libraryRepository, settingsDataStore, context = context)
        advanceUntilIdle()

        rejections.emit("rejected-token")
        advanceUntilIdle()

        coVerify { authRepository.handleRejectedSession("rejected-token") }
        assertEquals("Session rejected", viewModel.serverState.value.errorMessage)
        assertEquals("https://jf.example.com", viewModel.serverState.value.serverUrl)
    }

    @Test
    fun `startQuickConnect failure terminates polling and exposes error without misleading success`() = runTest(dispatcher) {
        every { authRepository.sessionRejections } returns emptyFlow()
        coEvery { authRepository.restoreSession() } returns AuthState.NotAuthenticated
        coEvery { authRepository.initiateQuickConnect(any()) } returns Result.failure(UnsupportedOperationException("Pairing is not supported; please use password login"))
        every { context.getString(R.string.auth_error_quick_connect, any()) } returns "Pairing is not supported"

        val viewModel = AuthViewModel(authRepository, libraryRepository, settingsDataStore, context = context)
        advanceUntilIdle()

        viewModel.startQuickConnect()
        advanceUntilIdle()

        val state = viewModel.quickConnectState.value
        assertFalse(state.isPolling)
        assertEquals("Pairing is not supported", state.errorMessage)
    }

    @Test
    fun `leaving quick connect stops a pairing that is approved afterwards`() = runTest(dispatcher) {
        coEvery { authRepository.restoreSession() } returns AuthState.NotAuthenticated
        coEvery { authRepository.initiateQuickConnect(any()) } returns
            Result.success(QuickConnectInitResult(code = "123456", secret = "secret"))
        val approval = CompletableDeferred<Unit>()
        coEvery { authRepository.checkQuickConnectState(any(), any()) } coAnswers {
            approval.await()
            Result.success(true)
        }

        val viewModel = AuthViewModel(authRepository, libraryRepository, settingsDataStore, context = context)
        advanceUntilIdle()
        viewModel.startQuickConnect()
        advanceUntilIdle()

        // The screen is left while the poll is still running, so the code is not
        // approved yet; the approval arrives after the user is already gone.
        viewModel.stopQuickConnect()
        approval.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 0) { authRepository.authenticateQuickConnect(any(), any()) }
        assertFalse(viewModel.quickConnectState.value.isAuthorized)
        assertFalse(viewModel.quickConnectState.value.isPolling)
    }

    @Test
    fun `a superseded connection attempt does not move the login screen`() = runTest(dispatcher) {
        coEvery { authRepository.restoreSession() } returns AuthState.NotAuthenticated
        val slowAnswer = CompletableDeferred<Result<ServerInfo>>()
        coEvery { authRepository.discoverServer("https://old.example.org") } coAnswers { slowAnswer.await() }
        coEvery { authRepository.discoverServer("https://new.example.org") } returns Result.success(
            ServerInfo(
                id = "adult-hub",
                name = "Adult Hub",
                version = "1.0.0",
                url = "https://new.example.org"
            )
        )

        val viewModel = AuthViewModel(authRepository, libraryRepository, settingsDataStore, context = context)
        advanceUntilIdle()

        viewModel.connectServer("https://old.example.org")
        advanceUntilIdle()
        viewModel.connectServer("https://new.example.org")
        advanceUntilIdle()

        // The address of the abandoned attempt answers last.
        slowAnswer.complete(
            Result.success(
                ServerInfo(
                    id = "adult-hub",
                    name = "Adult Hub",
                    version = "1.0.0",
                    url = "https://old.example.org"
                )
            )
        )
        advanceUntilIdle()

        assertEquals("https://new.example.org", viewModel.loginState.value.serverUrl)
        assertFalse(viewModel.serverState.value.isConnecting)
    }
}
