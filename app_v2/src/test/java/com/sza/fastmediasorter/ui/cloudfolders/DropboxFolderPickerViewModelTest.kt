package com.sza.fastmediasorter.ui.cloudfolders

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.cloud.AuthResult
import com.sza.fastmediasorter.data.cloud.CloudFile
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.DropboxClient
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.AddMultipleResult
import com.sza.fastmediasorter.domain.usecase.AddResourceUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DropboxFolderPickerViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dropboxClient: DropboxClient = mockk()
    private val resourceRepository: ResourceRepository = mockk()
    private val settingsRepository: SettingsRepository = mockk()
    private val addResourceUseCase: AddResourceUseCase = mockk()
    private val networkStateMonitor: NetworkStateMonitor = mockk()
    private val savedStateHandle = SavedStateHandle()

    private lateinit var viewModel: DropboxFolderPickerViewModel

    @Before
    fun setUp() {
        every { networkStateMonitor.isInternetAvailable() } returns true
        coEvery { dropboxClient.authenticate() } returns AuthResult.Success("test", "{}")
        viewModel = DropboxFolderPickerViewModel(
            context = context,
            dropboxClient = dropboxClient,
            resourceRepository = resourceRepository,
            settingsRepository = settingsRepository,
            addResourceUseCase = addResourceUseCase,
            networkStateMonitor = networkStateMonitor,
            savedStateHandle = savedStateHandle
        )
    }

    @Test
    fun `loadFolders cancels previous request and does not overwrite newer folder list`() = runTest {
        val slowDeferred = CompletableDeferred<CloudResult<List<CloudFile>>>()
        val fastResult = CloudResult.Success(
            listOf(
                CloudFile(id = "/sub/folderA", name = "Folder A", path = "/sub/folderA", isFolder = true)
            )
        )

        coEvery { dropboxClient.listFolders("") } coAnswers { slowDeferred.await() }
        coEvery { dropboxClient.listFolders("/sub") } returns fastResult

        // Initial load (root - folderId = "")
        viewModel.loadFolders()

        // Navigate into subfolder before initial load completes
        viewModel.navigateIntoFolder(CloudFolderItem(id = "/sub", name = "Sub", mimeType = null, isSelected = false))
        advanceUntilIdle()

        assertEquals(1, viewModel.state.value.folders.size)
        assertEquals("Folder A", viewModel.state.value.folders[0].name)

        // Complete the slow initial request late
        slowDeferred.complete(
            CloudResult.Success(
                listOf(
                    CloudFile(id = "/rootFolder", name = "Root Folder", path = "/rootFolder", isFolder = true)
                )
            )
        )
        advanceUntilIdle()

        // Should STILL be Folder A from the newer request
        assertEquals(1, viewModel.state.value.folders.size)
        assertEquals("Folder A", viewModel.state.value.folders[0].name)
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun `selectFolder emits FolderSelected with createdResourceIds`() = runTest {
        coEvery { dropboxClient.getAccountId() } returns "dbid:123"
        coEvery { resourceRepository.getAllResourcesSync() } returns emptyList()
        coEvery { settingsRepository.getSettings() } returns flowOf(AppSettings())
        coEvery { addResourceUseCase.addMultiple(any(), any()) } returns Result.success(
            AddMultipleResult(
                addedCount = 1,
                destinationsFull = false,
                skippedDestinations = 0,
                createdResourceIds = listOf(88L),
            )
        )

        viewModel.selectFolder(
            CloudFolderItem(id = "/photos", name = "Dropbox Photos", mimeType = null, isSelected = false)
        )
        advanceUntilIdle()

        assertEquals(DropboxFolderPickerEvent.FolderSelected(listOf(88L)), viewModel.events.first())
    }

    @Test
    fun `loadFolders reports offline message when auth fails offline`() = runTest {
        every { networkStateMonitor.isInternetAvailable() } returns false
        coEvery { dropboxClient.authenticate() } returns AuthResult.Error("auth failed")

        viewModel.loadFolders()
        advanceUntilIdle()

        assertEquals(
            DropboxFolderPickerEvent.ShowError(context.getString(R.string.error_network_phone_offline)),
            viewModel.events.first()
        )
        // The send only returns once the event was taken, and the loading flag is cleared after it.
        advanceUntilIdle()
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun `loadFolders reports auth message when auth fails online`() = runTest {
        every { networkStateMonitor.isInternetAvailable() } returns true
        coEvery { dropboxClient.authenticate() } returns AuthResult.Error("")

        viewModel.loadFolders()
        advanceUntilIdle()

        assertEquals(
            DropboxFolderPickerEvent.ShowError(context.getString(R.string.friendly_copy_error_auth_failed)),
            viewModel.events.first()
        )
        // The send only returns once the event was taken, and the loading flag is cleared after it.
        advanceUntilIdle()
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun `loadFolders reports offline message when listing fails offline`() = runTest {
        every { networkStateMonitor.isInternetAvailable() } returns false
        coEvery { dropboxClient.listFolders("") } returns CloudResult.Error("network error")

        viewModel.loadFolders()
        advanceUntilIdle()

        assertEquals(
            DropboxFolderPickerEvent.ShowError(context.getString(R.string.error_network_phone_offline)),
            viewModel.events.first()
        )
        // The send only returns once the event was taken, and the loading flag is cleared after it.
        advanceUntilIdle()
        assertFalse(viewModel.state.value.isLoading)
    }
}
