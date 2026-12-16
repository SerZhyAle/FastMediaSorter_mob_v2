package com.sza.fastmediasorter.wear.ui.exchange

import androidx.lifecycle.SavedStateHandle
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.domain.model.WearExchangeMessage
import com.sza.fastmediasorter.wear.domain.usecase.AttachAccountFolderUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ListAccountFoldersUseCase
import com.sza.fastmediasorter.wear.ui.settings.SettingsRoutes
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** S5564: Account folders surfaces known control-stream failures immediately without waiting for the 15s timeout. */
@OptIn(ExperimentalCoroutinesApi::class)
class WearAccountFoldersViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `device-revoked failure in stream failures sets Failed state immediately`() = runTest {
        val failures = MutableStateFlow<WearExchangeMessage?>(WearExchangeMessage.DEVICE_REVOKED)
        val listFolders = mockk<ListAccountFoldersUseCase> {
            every { failure(ENTRY_ID) } returns failures
            every { currentFailure(ENTRY_ID) } returns WearExchangeMessage.DEVICE_REVOKED
        }
        val attachFolder = mockk<AttachAccountFolderUseCase>()
        val savedState = SavedStateHandle(mapOf(SettingsRoutes.ARG_EXCHANGE_ENTRY to ENTRY_ID))

        val viewModel = WearAccountFoldersViewModel(savedState, listFolders, attachFolder)

        assertEquals(
            WearAccountFoldersUiState.Failed(WearExchangeMessage.DEVICE_REVOKED),
            viewModel.uiState.value,
        )
    }

    @Test
    fun `clearing stream failure after Failed retries and loads folders`() = runTest {
        val entry = WearExchangeEntry("exchange.example", PORT, "owner", "dev-1", null)
        val failures = MutableStateFlow<WearExchangeMessage?>(WearExchangeMessage.UNREACHABLE_SERVER)
        val listFolders = mockk<ListAccountFoldersUseCase> {
            every { failure(ENTRY_ID) } returns failures
            every { currentFailure(ENTRY_ID) } answers { failures.value }
            coEvery { entry(ENTRY_ID) } returns entry
            coEvery { this@mockk.invoke(entry) } returns Result.success(emptyList())
        }
        val attachFolder = mockk<AttachAccountFolderUseCase>()
        val savedState = SavedStateHandle(mapOf(SettingsRoutes.ARG_EXCHANGE_ENTRY to ENTRY_ID))

        val viewModel = WearAccountFoldersViewModel(savedState, listFolders, attachFolder)
        assertEquals(
            WearAccountFoldersUiState.Failed(WearExchangeMessage.UNREACHABLE_SERVER),
            viewModel.uiState.value,
        )

        failures.value = null
        assertEquals(WearAccountFoldersUiState.Listed(emptyList()), viewModel.uiState.value)
    }

    private companion object {
        const val ENTRY_ID = "exchange.example:8443/owner"
        const val PORT = 8443
    }
}
