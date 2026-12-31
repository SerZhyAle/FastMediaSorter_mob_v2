package com.sza.fastmediasorter.ui.cloudfolders

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.cloud.AuthResult
import com.sza.fastmediasorter.data.cloud.CloudAccountClientFactory
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudFile
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.DropboxClient
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.data.cloud.OneDriveRestClient
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.AddMultipleResult
import com.sza.fastmediasorter.domain.usecase.AddResourceUseCase
import com.sza.fastmediasorter.domain.usecase.ManageDriveFoldersUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.CapturingSlot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GoogleDriveFolderPickerViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val googleDriveClient: GoogleDriveRestClient = mockk()
    private val resourceRepository: ResourceRepository = mockk()
    private val settingsRepository: SettingsRepository = mockk()
    private val addResourceUseCase: AddResourceUseCase = mockk()
    private val boundClients = mutableMapOf<String, GoogleDriveRestClient>()
    private val networkStateMonitor: NetworkStateMonitor = mockk {
        every { isInternetAvailable() } returns true
    }

    private val factory = object : CloudAccountClientFactory {
        override fun createDropbox(): DropboxClient? = null
        override fun createGoogleDrive(boundAccount: String): GoogleDriveRestClient? =
            boundClients[boundAccount.lowercase()]
        override fun createOneDrive(boundAccount: String): OneDriveRestClient? = null
    }

    private lateinit var viewModel: GoogleDriveFolderPickerViewModel

    @Before
    fun setUp() {
        coEvery { googleDriveClient.authenticate() } returns AuthResult.Success("test", "{}")
        viewModel = createViewModel()
    }

    private fun createViewModel(
        accountEmail: String? = null,
        arbitraryFolderBrowse: Boolean = false
    ) = GoogleDriveFolderPickerViewModel(
        context = context,
        manageDriveFoldersUseCase = ManageDriveFoldersUseCase(
            CloudAccountClients(
                googleDriveClient = googleDriveClient,
                dropboxClient = mockk(relaxed = true),
                oneDriveClient = mockk(relaxed = true),
                factory = factory
            ),
            networkStateMonitor
        ),
        driveScopePolicy = mockk<GoogleDriveScopePolicy> {
            every { supportsArbitraryFolderBrowse } returns arbitraryFolderBrowse
        },
        resourceRepository = resourceRepository,
        addResourceUseCase = addResourceUseCase,
        settingsRepository = settingsRepository,
        savedStateHandle = SavedStateHandle(mapOf("extra_account_email" to accountEmail))
    )

    private fun captureAddedResources(): CapturingSlot<List<MediaResource>> {
        val added = slot<List<MediaResource>>()
        coEvery { resourceRepository.getAllResourcesSync() } returns emptyList()
        coEvery { settingsRepository.getSettings() } returns flowOf(AppSettings())
        coEvery { addResourceUseCase.addMultiple(capture(added), any()) } returns Result.success(
            AddMultipleResult(
                addedCount = 1,
                destinationsFull = false,
                skippedDestinations = 0,
                createdResourceIds = listOf(CREATED_RESOURCE_ID),
            )
        )
        return added
    }

    @Test
    fun `offline failure blames the network and not the credentials`() = runTest {
        every { networkStateMonitor.isInternetAvailable() } returns false
        coEvery { googleDriveClient.authenticate() } returns AuthResult.Error("no route")

        viewModel.loadFolders()

        assertEquals(
            GoogleDriveFolderPickerEvent.ShowError(context.getString(R.string.error_network_phone_offline)),
            viewModel.events.first()
        )
        assertTrue(viewModel.state.value.isOffline)
    }

    @Test
    fun `loadFolders queries nested folderId when in nested path`() = runTest {
        coEvery { googleDriveClient.listFolders(null) } returns CloudResult.Success(
            listOf(CloudFile(id = "root_child", name = "Root Child", path = "/root_child", isFolder = true))
        )
        coEvery { googleDriveClient.listFolders("nested_123") } returns CloudResult.Success(
            listOf(CloudFile(id = "nested_child", name = "Nested Child", path = "/nested_child", isFolder = true))
        )

        // Navigate into nested folder
        viewModel.navigateIntoFolder(
            CloudFolderItem(id = "nested_123", name = "Nested Folder", mimeType = null, isSelected = false)
        )
        advanceUntilIdle()

        assertEquals(2, viewModel.state.value.currentPath.size)
        assertEquals("nested_123", viewModel.state.value.currentPath.last().id)
        assertEquals(1, viewModel.state.value.folders.size)
        assertEquals("Nested Child", viewModel.state.value.folders[0].name)

        // Swipe refresh / reload in nested folder queries the nested folder id, not root
        viewModel.loadFolders()
        advanceUntilIdle()

        assertEquals(1, viewModel.state.value.folders.size)
        assertEquals("Nested Child", viewModel.state.value.folders[0].name)
    }

    @Test
    fun `loadFolders cancels previous request and does not overwrite newer folder list`() = runTest {
        val slowDeferred = CompletableDeferred<CloudResult<List<CloudFile>>>()
        val fastResult = CloudResult.Success(
            listOf(
                CloudFile(id = "sub_folder_id", name = "GDrive Sub Folder", path = "/sub", isFolder = true)
            )
        )

        coEvery { googleDriveClient.listFolders(null) } coAnswers { slowDeferred.await() }
        coEvery { googleDriveClient.listFolders("sub_id") } returns fastResult

        viewModel.loadFolders()

        viewModel.navigateIntoFolder(CloudFolderItem(id = "sub_id", name = "Sub", mimeType = null, isSelected = false))
        advanceUntilIdle()

        assertEquals(1, viewModel.state.value.folders.size)
        assertEquals("GDrive Sub Folder", viewModel.state.value.folders[0].name)

        slowDeferred.complete(
            CloudResult.Success(
                listOf(
                    CloudFile(id = "root_folder_id", name = "GDrive Root Folder", path = "/", isFolder = true)
                )
            )
        )
        advanceUntilIdle()

        assertEquals(1, viewModel.state.value.folders.size)
        assertEquals("GDrive Sub Folder", viewModel.state.value.folders[0].name)
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun `navigateBack pops path and reloads parent folder`() = runTest {
        coEvery { googleDriveClient.listFolders(null) } returns CloudResult.Success(
            listOf(CloudFile(id = "root_folder", name = "Root Folder", path = "/root", isFolder = true))
        )
        coEvery { googleDriveClient.listFolders("sub_id") } returns CloudResult.Success(
            listOf(CloudFile(id = "sub_child", name = "Sub Child", path = "/sub_child", isFolder = true))
        )

        viewModel.navigateIntoFolder(CloudFolderItem(id = "sub_id", name = "Sub", mimeType = null, isSelected = false))
        advanceUntilIdle()
        assertEquals(2, viewModel.state.value.currentPath.size)

        val handled = viewModel.navigateBack()
        assertTrue(handled)
        advanceUntilIdle()

        assertEquals(1, viewModel.state.value.currentPath.size)
        assertEquals("Root Folder", viewModel.state.value.folders[0].name)
        assertFalse(viewModel.state.value.canGoBack)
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
                createdResourceIds = listOf(77L),
            )
        )

        viewModel.selectFolder(
            CloudFolderItem(id = "folder_77", name = "Drive Photos", mimeType = null, isSelected = false)
        )
        advanceUntilIdle()

        assertEquals(GoogleDriveFolderPickerEvent.FolderSelected(listOf(77L)), viewModel.events.first())
    }

    @Test
    fun `only a build without arbitrary folder access offers to create an app folder`() {
        assertTrue(createViewModel(arbitraryFolderBrowse = false).appFoldersOnly)
        assertFalse(createViewModel(arbitraryFolderBrowse = true).appFoldersOnly)
    }

    @Test
    fun `loadFolders lists the requested account and never the live one`() = runTest {
        val boundClient = signedInBoundClient()
        coEvery { boundClient.listFolders(null) } returns CloudResult.Success(
            listOf(CloudFile(id = "f2", name = "Second Account Folder", path = "/", isFolder = true))
        )
        val boundViewModel = createViewModel(accountEmail = SECOND_ACCOUNT)

        boundViewModel.loadFolders()
        advanceUntilIdle()

        assertEquals(listOf("Second Account Folder"), boundViewModel.state.value.folders.map { it.name })
        coVerify(exactly = 0) { googleDriveClient.listFolders(any()) }
    }

    @Test
    fun `loadFolders asks to sign in when the requested account has no session`() = runTest {
        val unboundViewModel = createViewModel(accountEmail = SECOND_ACCOUNT)

        unboundViewModel.loadFolders()
        advanceUntilIdle()

        assertEquals(
            GoogleDriveFolderPickerEvent.ShowError(context.getString(R.string.friendly_copy_error_auth_failed)),
            unboundViewModel.events.first()
        )
        advanceUntilIdle()
        assertFalse(unboundViewModel.state.value.isLoading)
        coVerify(exactly = 0) { googleDriveClient.listFolders(any()) }
    }

    @Test
    fun `createAppFolder creates the folder in the requested account and adds it as a resource`() = runTest {
        val added = captureAddedResources()
        val boundClient = signedInBoundClient()
        coEvery { boundClient.createFolder("Holiday", null) } returns CloudResult.Success(
            CloudFile(id = "new_folder", name = "Holiday", path = "/", isFolder = true)
        )
        val boundViewModel = createViewModel(accountEmail = SECOND_ACCOUNT)

        boundViewModel.createAppFolder("Holiday")
        advanceUntilIdle()

        assertEquals(
            GoogleDriveFolderPickerEvent.FolderSelected(listOf(CREATED_RESOURCE_ID)),
            boundViewModel.events.first()
        )
        val resource = added.captured.single()
        assertEquals("new_folder", resource.cloudFolderId)
        assertEquals("Holiday", resource.name)
        assertEquals(SECOND_ACCOUNT, resource.credentialsId)
        assertFalse(boundViewModel.state.value.isLoading)
    }

    @Test
    fun `createAppFolder reuses a listed folder of the same name`() = runTest {
        val added = captureAddedResources()
        coEvery { googleDriveClient.listFolders(null) } returns CloudResult.Success(
            listOf(CloudFile(id = "existing", name = "Holiday", path = "/", isFolder = true))
        )
        viewModel.loadFolders()
        advanceUntilIdle()

        viewModel.createAppFolder("holiday")
        advanceUntilIdle()

        assertEquals(
            GoogleDriveFolderPickerEvent.FolderSelected(listOf(CREATED_RESOURCE_ID)),
            viewModel.events.first()
        )
        assertEquals("existing", added.captured.single().cloudFolderId)
        coVerify(exactly = 0) { googleDriveClient.createFolder(any(), any()) }
    }

    @Test
    fun `createAppFolder waits for the folder list before it takes the name as new`() = runTest {
        val added = captureAddedResources()
        val listing = CompletableDeferred<CloudResult<List<CloudFile>>>()
        coEvery { googleDriveClient.listFolders(null) } coAnswers { listing.await() }

        viewModel.loadFolders()
        viewModel.createAppFolder("Holiday")
        advanceUntilIdle()
        listing.complete(
            CloudResult.Success(
                listOf(CloudFile(id = "existing", name = "Holiday", path = "/", isFolder = true))
            )
        )
        advanceUntilIdle()

        assertEquals(
            GoogleDriveFolderPickerEvent.FolderSelected(listOf(CREATED_RESOURCE_ID)),
            viewModel.events.first()
        )
        assertEquals("existing", added.captured.single().cloudFolderId)
        coVerify(exactly = 0) { googleDriveClient.createFolder(any(), any()) }
    }

    @Test
    fun `createAppFolder confirmed twice asks Drive for one folder`() = runTest {
        captureAddedResources()
        val answer = CompletableDeferred<CloudResult<CloudFile>>()
        coEvery { googleDriveClient.createFolder("Holiday", null) } coAnswers { answer.await() }

        viewModel.createAppFolder("Holiday")
        advanceUntilIdle()
        viewModel.createAppFolder("Holiday")
        answer.complete(
            CloudResult.Success(CloudFile(id = "new_folder", name = "Holiday", path = "/", isFolder = true))
        )
        advanceUntilIdle()

        coVerify(exactly = 1) { googleDriveClient.createFolder(any(), any()) }
    }

    @Test
    fun `createAppFolder reports a refused folder and adds nothing`() = runTest {
        coEvery { googleDriveClient.createFolder("Holiday", null) } returns CloudResult.Error("refused")

        viewModel.createAppFolder("Holiday")
        advanceUntilIdle()

        assertEquals(
            GoogleDriveFolderPickerEvent.ShowError(context.getString(R.string.cloud_create_folder_failed)),
            viewModel.events.first()
        )
        advanceUntilIdle()
        assertFalse(viewModel.state.value.isLoading)
        assertTrue(viewModel.state.value.folders.isEmpty())
        coVerify(exactly = 0) { addResourceUseCase.addMultiple(any(), any()) }
    }

    private fun signedInBoundClient(): GoogleDriveRestClient {
        val client = mockk<GoogleDriveRestClient>()
        coEvery { client.tryRestoreForAccount(SECOND_ACCOUNT) } returns true
        coEvery { client.authenticate() } returns AuthResult.Success(SECOND_ACCOUNT, "{}")
        boundClients[SECOND_ACCOUNT] = client
        return client
    }

    private companion object {
        const val SECOND_ACCOUNT = "second@example.com"
        const val CREATED_RESOURCE_ID = 91L
    }
}
