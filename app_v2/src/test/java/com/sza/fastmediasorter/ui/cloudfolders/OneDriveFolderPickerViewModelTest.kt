package com.sza.fastmediasorter.ui.cloudfolders

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.cloud.CloudAccountClientFactory
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudFile
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.DropboxClient
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.data.cloud.OneDriveRestClient
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.AddMultipleResult
import com.sza.fastmediasorter.domain.usecase.AddResourceUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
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
class OneDriveFolderPickerViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val defaultOneDriveClient: OneDriveRestClient = mockk(relaxed = true)
    private val boundClients = mutableMapOf<String, OneDriveRestClient>()
    private val resourceRepository: ResourceRepository = mockk()
    private val settingsRepository: SettingsRepository = mockk()
    private val addResourceUseCase: AddResourceUseCase = mockk()
    private val networkStateMonitor: NetworkStateMonitor = mockk()

    private val factory = object : CloudAccountClientFactory {
        override fun createDropbox(): DropboxClient? = null
        override fun createGoogleDrive(boundAccount: String): GoogleDriveRestClient? = null
        override fun createOneDrive(boundAccount: String): OneDriveRestClient? =
            boundClients[boundAccount.lowercase()]
    }

    private lateinit var accountClients: CloudAccountClients
    private lateinit var viewModel: OneDriveFolderPickerViewModel

    @Before
    fun setUp() {
        every { networkStateMonitor.isInternetAvailable() } returns true
        every { defaultOneDriveClient.isAuthenticated() } returns true
        coEvery { defaultOneDriveClient.tryRestoreFromStorage() } returns true
        accountClients = CloudAccountClients(
            googleDriveClient = mockk(relaxed = true),
            dropboxClient = mockk(relaxed = true),
            oneDriveClient = defaultOneDriveClient,
            factory = factory
        )
        viewModel = OneDriveFolderPickerViewModel(
            context = context,
            accountClients = accountClients,
            resourceRepository = resourceRepository,
            settingsRepository = settingsRepository,
            addResourceUseCase = addResourceUseCase,
            networkStateMonitor = networkStateMonitor,
            savedStateHandle = SavedStateHandle()
        )
    }

    @Test
    fun `loadFolders cancels previous request and does not overwrite newer folder list`() = runTest {
        val slowDeferred = CompletableDeferred<CloudResult<List<CloudFile>>>()
        val fastResult = CloudResult.Success(
            listOf(
                CloudFile(id = "sub_folder_id", name = "OneDrive Sub Folder", path = "/sub", isFolder = true)
            )
        )

        coEvery { defaultOneDriveClient.listFolders("root") } coAnswers { slowDeferred.await() }
        coEvery { defaultOneDriveClient.listFolders("sub_id") } returns fastResult

        // Initial load (root)
        viewModel.loadFolders()

        // Navigate into subfolder before initial load completes
        viewModel.navigateIntoFolder(CloudFolderItem(id = "sub_id", name = "Sub", mimeType = null, isSelected = false))
        advanceUntilIdle()

        assertEquals(1, viewModel.state.value.folders.size)
        assertEquals("OneDrive Sub Folder", viewModel.state.value.folders[0].name)

        // Complete the slow initial request late
        slowDeferred.complete(
            CloudResult.Success(
                listOf(
                    CloudFile(id = "root_folder_id", name = "OneDrive Root Folder", path = "/", isFolder = true)
                )
            )
        )
        advanceUntilIdle()

        // Stale result should NOT overwrite
        assertEquals(1, viewModel.state.value.folders.size)
        assertEquals("OneDrive Sub Folder", viewModel.state.value.folders[0].name)
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun `loadFolders acquires bound client when extra_account_email is provided`() = runTest {
        val secondClient: OneDriveRestClient = mockk(relaxed = true)
        every { secondClient.isAuthenticated() } returns true
        every { secondClient.getAccountEmail() } returns "second@outlook.com"
        coEvery { secondClient.tryRestoreForAccount("second@outlook.com") } returns true
        coEvery { secondClient.listFolders("root") } returns CloudResult.Success(
            listOf(CloudFile(id = "f2", name = "Second Account Folder", path = "/", isFolder = true))
        )
        boundClients["second@outlook.com"] = secondClient

        val boundVm = OneDriveFolderPickerViewModel(
            context = context,
            accountClients = accountClients,
            resourceRepository = resourceRepository,
            settingsRepository = settingsRepository,
            addResourceUseCase = addResourceUseCase,
            networkStateMonitor = networkStateMonitor,
            savedStateHandle = SavedStateHandle(mapOf("extra_account_email" to "second@outlook.com"))
        )

        boundVm.loadFolders()
        advanceUntilIdle()

        assertEquals(1, boundVm.state.value.folders.size)
        assertEquals("Second Account Folder", boundVm.state.value.folders[0].name)
        coVerify(exactly = 1) { secondClient.listFolders("root") }
        coVerify(exactly = 0) { defaultOneDriveClient.listFolders(any()) }
    }

    @Test
    fun `selectFolder emits FolderSelected with createdResourceIds`() = runTest {
        coEvery { resourceRepository.getAllResourcesSync() } returns emptyList()
        coEvery { settingsRepository.getSettings() } returns flowOf(AppSettings())
        coEvery { addResourceUseCase.addMultiple(any(), any()) } returns Result.success(
            AddMultipleResult(
                addedCount = 1,
                destinationsFull = false,
                skippedDestinations = 0,
                createdResourceIds = listOf(99L),
            )
        )

        viewModel.selectFolder(
            CloudFolderItem(id = "od_99", name = "OneDrive Photos", mimeType = null, isSelected = false)
        )
        advanceUntilIdle()

        assertEquals(OneDriveFolderPickerEvent.FolderSelected(listOf(99L)), viewModel.events.first())
    }

    @Test
    fun `loadFolders reports offline message when auth fails offline`() = runTest {
        every { networkStateMonitor.isInternetAvailable() } returns false
        every { defaultOneDriveClient.isAuthenticated() } returns false
        coEvery { defaultOneDriveClient.tryRestoreFromStorage() } returns false

        viewModel.loadFolders()
        advanceUntilIdle()

        assertEquals(
            OneDriveFolderPickerEvent.ShowError(context.getString(R.string.error_network_phone_offline)),
            viewModel.events.first()
        )
        // The send only returns once the event was taken, and the loading flag is cleared after it.
        advanceUntilIdle()
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun `loadFolders reports auth message when auth fails online`() = runTest {
        every { networkStateMonitor.isInternetAvailable() } returns true
        every { defaultOneDriveClient.isAuthenticated() } returns false
        coEvery { defaultOneDriveClient.tryRestoreFromStorage() } returns false

        viewModel.loadFolders()
        advanceUntilIdle()

        assertEquals(
            OneDriveFolderPickerEvent.ShowError(context.getString(R.string.friendly_copy_error_auth_failed)),
            viewModel.events.first()
        )
        // The send only returns once the event was taken, and the loading flag is cleared after it.
        advanceUntilIdle()
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun `loadFolders reports offline message when listing fails offline`() = runTest {
        every { networkStateMonitor.isInternetAvailable() } returns false
        coEvery { defaultOneDriveClient.listFolders("root") } returns CloudResult.Error("network error")

        viewModel.loadFolders()
        advanceUntilIdle()

        assertEquals(
            OneDriveFolderPickerEvent.ShowError(context.getString(R.string.error_network_phone_offline)),
            viewModel.events.first()
        )
        // The send only returns once the event was taken, and the loading flag is cleared after it.
        advanceUntilIdle()
        assertFalse(viewModel.state.value.isLoading)
    }
}
