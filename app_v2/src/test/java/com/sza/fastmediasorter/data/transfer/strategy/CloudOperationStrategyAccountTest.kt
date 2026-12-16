package com.sza.fastmediasorter.data.transfer.strategy

import com.sza.fastmediasorter.data.cloud.CloudAccountAuthRequiredException
import com.sza.fastmediasorter.data.cloud.CloudAccountClientFactory
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudFile
import com.sza.fastmediasorter.data.cloud.CloudOwnerAccountResolver
import com.sza.fastmediasorter.data.cloud.CloudProvider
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * FMSAND-5674: the strategy runs every operation in the account its location names, or the account that
 * owns an account-less location, and stops with a sign-in request instead of using another live account.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudOperationStrategyAccountTest {

    private val defaultDropbox = mockk<DropboxClient>(relaxed = true)
    private val defaultOneDrive = mockk<OneDriveRestClient>(relaxed = true)
    private val accountOne = dropboxAccount()
    private val accountTwo = dropboxAccount()
    private val oneDriveOne = oneDriveAccount("first@outlook.com")
    private val oneDriveTwo = oneDriveAccount("second@outlook.com")
    private val queue = ArrayDeque(listOf(accountOne, accountTwo))

    private val factory = object : CloudAccountClientFactory {
        override fun createDropbox(): DropboxClient? = queue.removeFirstOrNull()

        override fun createGoogleDrive(boundAccount: String): GoogleDriveRestClient? = null

        override fun createOneDrive(boundAccount: String): OneDriveRestClient? = when {
            boundAccount.equals("first@outlook.com", ignoreCase = true) -> oneDriveOne
            boundAccount.equals("second@outlook.com", ignoreCase = true) -> oneDriveTwo
            else -> null
        }
    }
    private val ownerResolver = mockk<CloudOwnerAccountResolver> {
        coEvery { accountFor(any(), any()) } returns OwnerAccount.None
    }
    private val strategy = CloudOperationStrategy(
        context = mockk(relaxed = true),
        accountClients = CloudAccountClients(
            mockk<GoogleDriveRestClient>(relaxed = true),
            defaultDropbox,
            defaultOneDrive,
            factory
        ),
        ownerResolver = ownerResolver,
        stagingDir = mockk(relaxed = true),
        stagingRegistry = mockk(relaxed = true),
        destinationClassifier = mockk(relaxed = true),
        destinationWriter = mockk(relaxed = true),
    )

    private fun dropboxAccount(): DropboxClient = mockk(relaxed = true) {
        every { isAuthenticated() } returns true
        coEvery { tryRestoreForAccount(any()) } returns true
    }

    private fun oneDriveAccount(email: String): OneDriveRestClient = mockk(relaxed = true) {
        every { isAuthenticated() } returns true
        every { getAccountEmail() } returns email
        coEvery { tryRestoreForAccount(email) } returns true
    }

    private val copied = CloudFile(id = "id", name = "a.jpg", path = "/Archive/a.jpg", isFolder = false)

    @Test
    fun `delete of an account-form location runs only in that account`() = runBlocking {
        coEvery { accountOne.deleteFile("Photos/a.jpg") } returns CloudResult.Success(true)

        val result = strategy.deleteFile("cloud://dropbox~dbid%3AONE/Photos/a.jpg")

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { accountOne.deleteFile("Photos/a.jpg") }
        coVerify(exactly = 0) { accountTwo.deleteFile(any()) }
        coVerify(exactly = 0) { defaultDropbox.deleteFile(any()) }
    }

    @Test
    fun `an account-less location with one owner runs in the owner account`() = runBlocking {
        coEvery { ownerResolver.accountFor(CloudProvider.DROPBOX, any()) } returns OwnerAccount.Account("dbid:ONE")
        coEvery { accountOne.deleteFile("Photos/a.jpg") } returns CloudResult.Success(true)

        val result = strategy.deleteFile("cloud://dropbox/Photos/a.jpg")

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { accountOne.deleteFile("Photos/a.jpg") }
        coVerify(exactly = 0) { defaultDropbox.deleteFile(any()) }
    }

    @Test
    fun `an account without a session fails with a sign-in request and touches no other account`() = runBlocking {
        coEvery { accountOne.tryRestoreForAccount("dbid:GONE") } returns false

        val result = strategy.deleteFile("cloud://dropbox~dbid%3AGONE/Photos/a.jpg")

        val error = result.exceptionOrNull()
        assertTrue(error is CloudAccountAuthRequiredException)
        assertEquals("dbid:GONE", (error as CloudAccountAuthRequiredException).accountKey)
        coVerify(exactly = 0) { defaultDropbox.deleteFile(any()) }
    }

    @Test
    fun `an account-less location that two accounts could own is a sign-in request`() = runBlocking {
        coEvery { ownerResolver.accountFor(CloudProvider.DROPBOX, any()) } returns OwnerAccount.Ambiguous

        val result = strategy.deleteFile("cloud://dropbox/Photos/a.jpg")

        val error = result.exceptionOrNull()
        assertTrue(error is CloudAccountAuthRequiredException)
        coVerify(exactly = 0) { defaultDropbox.deleteFile(any()) }
        coVerify(exactly = 0) { accountOne.deleteFile(any()) }
    }

    @Test
    fun `copy inside one account uses the native copy of that account`() = runBlocking {
        coEvery { accountOne.copyFile("Photos/a.jpg", "/Archive", "a.jpg") } returns CloudResult.Success(copied)

        val result = strategy.copyFile(
            "cloud://dropbox~dbid%3AONE/Photos/a.jpg",
            "cloud://dropbox~dbid%3AONE/Archive/a.jpg",
            overwrite = true,
            progressCallback = null
        )

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { accountOne.copyFile("Photos/a.jpg", "/Archive", "a.jpg") }
    }

    @Test
    fun `copy between two accounts of one provider never uses a native copy`() = runBlocking {
        // The download-then-upload route needs a real destination writer, so the outcome is not asserted;
        // what must hold is that no client ran the single-client native copy.
        strategy.copyFile(
            "cloud://dropbox~dbid%3AONE/Photos/a.jpg",
            "cloud://dropbox~dbid%3ATWO/Photos/a.jpg",
            overwrite = true,
            progressCallback = null
        )

        coVerify(exactly = 0) { accountOne.copyFile(any(), any(), any()) }
        coVerify(exactly = 0) { accountTwo.copyFile(any(), any(), any()) }
        coVerify(exactly = 0) { defaultDropbox.copyFile(any(), any(), any()) }
    }

    @Test
    fun `equal paths in two accounts are not the same folder`() = runBlocking {
        val result = strategy.moveFile(
            "cloud://dropbox~dbid%3AONE/Photos/a.jpg",
            "cloud://dropbox~dbid%3ATWO/Photos/a.jpg"
        )

        val message = result.exceptionOrNull()?.message.orEmpty()
        assertTrue("identical-folder refusal must not fire across accounts: $message", "identical" !in message)
        coVerify(exactly = 0) { accountOne.moveFile(any(), any()) }
    }

    @Test
    fun `onedrive copy between two accounts never uses native copy`() = runBlocking {
        strategy.copyFile(
            "cloud://onedrive~first%40outlook.com/ITEM_ONE",
            "cloud://onedrive~second%40outlook.com/DIR_TWO/a.jpg",
            overwrite = true,
            progressCallback = null
        )

        coVerify(exactly = 0) { oneDriveOne.copyFile(any(), any(), any()) }
        coVerify(exactly = 0) { oneDriveTwo.copyFile(any(), any(), any()) }
        coVerify(exactly = 0) { defaultOneDrive.copyFile(any(), any(), any()) }
    }
}
