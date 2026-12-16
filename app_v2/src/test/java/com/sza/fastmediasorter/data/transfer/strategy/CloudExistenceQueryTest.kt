package com.sza.fastmediasorter.data.transfer.strategy

import com.sza.fastmediasorter.data.cloud.CloudAccountClientFactory
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S5196: a cloud existence query that was not answered must reach the caller as a failure - only the
 * provider's own negative answer says a name is free.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudExistenceQueryTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val drive = mockk<GoogleDriveRestClient>(relaxed = true)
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
        accountClients = CloudAccountClients(drive, mockk(relaxed = true), mockk(relaxed = true), noAccountFactory),
        ownerResolver = ownerResolver,
        stagingDir = mockk(relaxed = true),
        stagingRegistry = mockk(relaxed = true),
        destinationClassifier = mockk(relaxed = true),
        destinationWriter = mockk(relaxed = true)
    )

    @Before
    fun signIn() {
        every { drive.isAuthenticated() } returns true
    }

    @Test
    fun `a failed name query fails exists without a metadata fallback`() = runBlocking {
        coEvery { drive.fileExists("a.jpg", "parent") } returns CloudResult.Error("offline")

        val result = strategy.exists("cloud://google_drive/parent/a.jpg")

        assertTrue(result.isFailure)
        coVerify(exactly = 0) { drive.getFileMetadata(any()) }
    }

    @Test
    fun `a free name is confirmed absent`() = runBlocking {
        coEvery { drive.fileExists("a.jpg", "parent") } returns CloudResult.Success(false)

        assertEquals(false, strategy.exists("cloud://google_drive/parent/a.jpg").getOrNull())
    }

    @Test
    fun `an item the provider reports missing is confirmed absent`() = runBlocking {
        coEvery { drive.getFileMetadata("item") } returns CloudResult.Error("not found", isNotFound = true)

        assertEquals(false, strategy.exists("cloud://google_drive/item").getOrNull())
    }

    @Test
    fun `a failed metadata query fails exists`() = runBlocking {
        coEvery { drive.getFileMetadata("item") } returns CloudResult.Error("offline")

        assertTrue(strategy.exists("cloud://google_drive/item").isFailure)
    }

    @Test
    fun `an upload without overwrite is refused after a failed name query`() = runBlocking {
        coEvery { drive.fileExists("a.jpg", "parent") } returns CloudResult.Error("offline")
        val source = folder.newFile("a.jpg")

        val result = strategy.copyFile(source.absolutePath, "cloud://google_drive/parent/a.jpg", false, null)

        assertTrue(result.isFailure)
        coVerify(exactly = 0) { drive.uploadFile(any(), any(), any(), any(), any(), any(), any()) }
    }
}
