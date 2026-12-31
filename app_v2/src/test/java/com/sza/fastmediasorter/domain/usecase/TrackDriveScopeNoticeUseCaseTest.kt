package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.cloud.CloudAccountClient
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudFile
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.data.local.preferences.BrowseStateDataStore
import com.sza.fastmediasorter.data.network.exceptions.NetworkConnectionLostException
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.testing.createMediaResource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackDriveScopeNoticeUseCaseTest {

    private val scopePolicy: GoogleDriveScopePolicy = mockk {
        every { supportsArbitraryFolderBrowse } returns false
    }
    private val client: GoogleDriveRestClient = mockk()
    private val accountClients: CloudAccountClients = mockk {
        coEvery { acquire(CloudProvider.GOOGLE_DRIVE, ACCOUNT) } returns CloudAccountClient.Ready(client)
    }
    private var acknowledged = false
    private val store: BrowseStateDataStore = mockk {
        coEvery { isDriveScopeNoticeAcknowledged(any()) } answers { acknowledged }
        coEvery { acknowledgeDriveScopeNotice(any()) } answers { acknowledged = true }
    }
    private val useCase = TrackDriveScopeNoticeUseCase(scopePolicy, accountClients, store)

    private val driveFolder = createMediaResource(
        type = ResourceType.CLOUD,
        path = "cloud://google_drive/$FOLDER_ID",
        cloudProvider = CloudProvider.GOOGLE_DRIVE,
        cloudFolderId = FOLDER_ID,
        credentialsId = ACCOUNT
    )

    @Test
    fun `a folder Drive answers as not found is lost`() = runTest {
        coEvery { client.getFileMetadata(FOLDER_ID) } returns CloudResult.Error("gone", isNotFound = true)

        assertTrue(useCase.isOwed(driveFolder))
    }

    @Test
    fun `an acknowledged notice is not owed again and Drive is not asked`() = runTest {
        useCase.acknowledge(driveFolder.id)

        assertFalse(useCase.isOwed(driveFolder))
        coVerify(exactly = 0) { accountClients.acquire(any(), any()) }
    }

    @Test
    fun `the whole of My Drive is asked by its root id`() = runTest {
        coEvery { client.getFileMetadata("root") } returns CloudResult.Error("gone", isNotFound = true)

        assertTrue(useCase.isOwed(driveFolder.copy(cloudFolderId = null)))
    }

    @Test
    fun `an app-created folder that is simply empty is not lost`() = runTest {
        coEvery { client.getFileMetadata(FOLDER_ID) } returns CloudResult.Success(
            CloudFile(id = FOLDER_ID, name = "Mine", path = "/", isFolder = true)
        )

        assertFalse(useCase.isOwed(driveFolder))
    }

    @Test
    fun `a failure other than not found is not read as lost access`() = runTest {
        coEvery { client.getFileMetadata(FOLDER_ID) } returns CloudResult.Error("server error")

        assertFalse(useCase.isOwed(driveFolder))
    }

    @Test
    fun `an account without a session is left to the sign-in prompt`() = runTest {
        coEvery { accountClients.acquire(CloudProvider.GOOGLE_DRIVE, ACCOUNT) } returns
            CloudAccountClient.AuthRequired(CloudProvider.GOOGLE_DRIVE, ACCOUNT)

        assertFalse(useCase.isOwed(driveFolder))
    }

    @Test
    fun `a lost connection does not escape the check`() = runTest {
        coEvery { accountClients.acquire(CloudProvider.GOOGLE_DRIVE, ACCOUNT) } throws
            NetworkConnectionLostException()

        assertFalse(useCase.isOwed(driveFolder))
    }

    @Test
    fun `a build with full Drive access never asks`() = runTest {
        every { scopePolicy.supportsArbitraryFolderBrowse } returns true

        assertFalse(useCase.isOwed(driveFolder))
        coVerify(exactly = 0) { accountClients.acquire(any(), any()) }
    }

    @Test
    fun `another provider is never asked`() = runTest {
        assertFalse(useCase.isOwed(driveFolder.copy(cloudProvider = CloudProvider.DROPBOX)))
        coVerify(exactly = 0) { accountClients.acquire(any(), any()) }
    }

    private companion object {
        const val ACCOUNT = "owner@example.com"
        const val FOLDER_ID = "saved_folder_id"
    }
}
