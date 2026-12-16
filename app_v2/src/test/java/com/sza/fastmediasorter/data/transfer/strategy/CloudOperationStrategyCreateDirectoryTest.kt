package com.sza.fastmediasorter.data.transfer.strategy

import com.sza.fastmediasorter.data.cloud.CloudAccountClientFactory
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudFile
import com.sza.fastmediasorter.data.cloud.CloudOwnerAccountResolver
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.DropboxClient
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.data.cloud.OneDriveRestClient
import com.sza.fastmediasorter.data.cloud.OwnerAccount
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudOperationStrategyCreateDirectoryTest {

    private val drive = mockk<GoogleDriveRestClient>(relaxed = true)
    private val dropbox = mockk<DropboxClient>(relaxed = true)
    private val oneDrive = mockk<OneDriveRestClient>(relaxed = true)
    private val noAccountFactory = object : CloudAccountClientFactory {
        override fun createDropbox(): DropboxClient? = null

        override fun createGoogleDrive(boundAccount: String): GoogleDriveRestClient? = null

        override fun createOneDrive(boundAccount: String): OneDriveRestClient? = null
    }
    private val ownerResolver = mockk<CloudOwnerAccountResolver> {
        coEvery { accountFor(any(), any()) } returns OwnerAccount.None
    }
    private val strategy = CloudOperationStrategy(
        context = mockk(relaxed = true),
        accountClients = CloudAccountClients(drive, dropbox, oneDrive, noAccountFactory),
        ownerResolver = ownerResolver,
        stagingDir = mockk(relaxed = true),
        stagingRegistry = mockk(relaxed = true),
        destinationClassifier = mockk(relaxed = true),
        destinationWriter = mockk(relaxed = true),
    )

    private val createdFolder = CloudFile(
        id = "created-id",
        name = "test_media",
        path = "/test_media",
        isFolder = true,
    )

    @Before
    fun signIn() {
        every { drive.isAuthenticated() } returns true
        every { dropbox.isAuthenticated() } returns true
        every { oneDrive.isAuthenticated() } returns true
    }

    @Test
    fun `createDirectory handles canonical and legacy single-slash Google Drive paths`() = runBlocking {
        coEvery { drive.createFolder("test_media", "folder123") } returns CloudResult.Success(createdFolder)

        assertTrue(strategy.createDirectory("cloud://google_drive/folder123/test_media").isSuccess)
        assertTrue(strategy.createDirectory("cloud:/google_drive/folder123/test_media").isSuccess)
        coVerify(exactly = 2) { drive.createFolder("test_media", "folder123") }
    }

    @Test
    fun `createDirectory handles OneDrive folder and root paths`() = runBlocking {
        coEvery { oneDrive.createFolder("test_media", "item123") } returns CloudResult.Success(createdFolder)
        coEvery { oneDrive.createFolder("test_media", "root") } returns CloudResult.Success(createdFolder)

        assertTrue(strategy.createDirectory("cloud://onedrive/item123/test_media").isSuccess)
        assertTrue(strategy.createDirectory("cloud:/onedrive/root/test_media").isSuccess)
        coVerify(exactly = 1) { oneDrive.createFolder("test_media", "item123") }
        coVerify(exactly = 1) { oneDrive.createFolder("test_media", "root") }
    }

    @Test
    fun `createDirectory handles Dropbox subfolder and root single-segment paths`() = runBlocking {
        coEvery { dropbox.createFolder("test_media", "/Photos") } returns CloudResult.Success(createdFolder)
        coEvery { dropbox.createFolder("test_media", null) } returns CloudResult.Success(createdFolder)

        assertTrue(strategy.createDirectory("cloud://dropbox/Photos/test_media").isSuccess)
        assertTrue(strategy.createDirectory("cloud://dropbox/test_media").isSuccess)
        coVerify(exactly = 1) { dropbox.createFolder("test_media", "/Photos") }
        coVerify(exactly = 1) { dropbox.createFolder("test_media", null) }
    }

    @Test
    fun `createDirectory still rejects single-segment Google Drive path`() = runBlocking {
        val result = strategy.createDirectory("cloud://google_drive/folder123")

        assertTrue(result.isFailure)
        coVerify(exactly = 0) { drive.createFolder(any(), any()) }
    }

    @Test
    fun `createDirectory restores OneDrive session when not authenticated in memory`() = runBlocking {
        every { oneDrive.isAuthenticated() } returns false
        coEvery { oneDrive.tryRestoreFromStorage() } returns true
        coEvery { oneDrive.createFolder("test_media", "item123") } returns CloudResult.Success(createdFolder)

        assertTrue(strategy.createDirectory("cloud://onedrive/item123/test_media").isSuccess)
        coVerify(exactly = 1) { oneDrive.tryRestoreFromStorage() }
        coVerify(exactly = 1) { oneDrive.createFolder("test_media", "item123") }
    }
}
