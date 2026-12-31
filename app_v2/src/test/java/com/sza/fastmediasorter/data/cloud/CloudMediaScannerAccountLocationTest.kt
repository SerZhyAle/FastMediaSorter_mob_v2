package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.testing.createMediaResource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * FMSAND-5674, FMSAND-5687: the scanner finds the resource or subfolder of the account it was asked
 * for, scans it with that account's client and names the account in every file location it returns.
 */
class CloudMediaScannerAccountLocationTest {

    private val clientOne = dropboxAccount()
    private val clientTwo = dropboxAccount()
    private val defaultClient = dropboxAccount()
    private val driveAlice = googleDriveAccount()
    private val driveBob = googleDriveAccount()
    private val defaultDriveClient = googleDriveAccount()
    private val oneDriveCarol = oneDriveAccount("carol@example.com")
    private val defaultOneDriveClient = oneDriveAccount(null)
    private val queue = ArrayDeque(listOf(clientOne, clientTwo))

    private val factory = object : CloudAccountClientFactory {
        override fun createDropbox(): DropboxClient? = queue.removeFirstOrNull()

        override fun createGoogleDrive(boundAccount: String): GoogleDriveRestClient? =
            when (boundAccount.lowercase()) {
                "alice@example.com" -> driveAlice
                "bob@example.com" -> driveBob
                else -> null
            }

        override fun createOneDrive(boundAccount: String): OneDriveRestClient? =
            when (boundAccount.lowercase()) {
                "carol@example.com" -> oneDriveCarol
                else -> null
            }
    }

    private val resources = listOf(
        dropboxResource(id = 1L, account = "dbid:ONE"),
        dropboxResource(id = 2L, account = "dbid:TWO"),
        dropboxResource(id = 3L, account = null, path = "cloud://dropbox/Legacy", folder = "/Legacy"),
        dropboxResource(id = 4L, account = "dbid:ONE", path = "cloud://dropbox/Summer", folder = "/Summer"),
        cloudResource(
            id = 5L,
            provider = CloudProvider.GOOGLE_DRIVE,
            account = "alice@example.com",
            folder = "drive-root-a"
        ),
        cloudResource(
            id = 6L,
            provider = CloudProvider.GOOGLE_DRIVE,
            account = "bob@example.com",
            folder = "drive-root-b"
        ),
        cloudResource(
            id = 7L,
            provider = CloudProvider.ONEDRIVE,
            account = "carol@example.com",
            folder = "od-root-c"
        )
    )
    private val resourceRepository = mockk<ResourceRepository> {
        coEvery { getAllResourcesSync() } returns resources
    }
    private val accountClients = CloudAccountClients(
        googleDriveClient = defaultDriveClient,
        dropboxClient = defaultClient,
        oneDriveClient = defaultOneDriveClient,
        factory = factory
    )
    private val scanner = CloudMediaScanner(
        context = mockk(relaxed = true),
        accountClients = accountClients,
        resourceRepository = resourceRepository,
        cloudPathParser = CloudPathParser(),
        ownerResolver = CloudOwnerAccountResolver(resourceRepository)
    )

    private fun dropboxAccount(): DropboxClient = mockk(relaxed = true) {
        every { isAuthenticated() } returns true
        coEvery { tryRestoreForAccount(any()) } returns true
    }

    private fun googleDriveAccount(): GoogleDriveRestClient = mockk(relaxed = true) {
        every { isAuthenticated() } returns true
        coEvery { tryRestoreForAccount(any()) } returns true
    }

    // FMSAND-5674: a OneDrive client serves a resource only while its live session is that account.
    private fun oneDriveAccount(email: String?): OneDriveRestClient = mockk(relaxed = true) {
        every { isAuthenticated() } returns true
        every { getAccountEmail() } returns email
        coEvery { tryRestoreForAccount(any()) } returns true
    }

    private fun dropboxResource(
        id: Long,
        account: String?,
        path: String = "cloud://dropbox/Photos",
        folder: String = "/Photos"
    ) = createMediaResource(
        id = id,
        path = path,
        type = ResourceType.CLOUD,
        credentialsId = account,
        cloudProvider = CloudProvider.DROPBOX,
        cloudFolderId = folder
    )

    private fun cloudResource(
        id: Long,
        provider: CloudProvider,
        account: String?,
        folder: String
    ) = createMediaResource(
        id = id,
        path = "cloud://${provider.name.lowercase()}/$folder",
        type = ResourceType.CLOUD,
        credentialsId = account,
        cloudProvider = provider,
        cloudFolderId = folder
    )

    private fun listing(folder: String, names: List<String> = listOf("a.jpg")) = CloudResult.Success(
        names.map { name ->
            CloudFile(
                id = "$folder/$name",
                name = name,
                path = "$folder/$name",
                isFolder = false,
                size = 10L,
                mimeType = "image/jpeg"
            )
        } to null as String?
    )

    private fun listingWithFolder(
        folderId: String,
        folderName: String,
        fileId: String,
        fileName: String
    ) = CloudResult.Success(
        listOf(
            CloudFile(id = folderId, name = folderName, path = folderId, isFolder = true),
            CloudFile(
                id = fileId,
                name = fileName,
                path = fileId,
                isFolder = false,
                size = 10L,
                mimeType = "image/jpeg"
            )
        ) to null as String?
    )

    private suspend fun listDir(path: String, account: String?) = scanner.listDirectoryContents(
        path = path,
        supportedTypes = setOf(MediaType.IMAGE),
        sizeFilter = null,
        credentialsId = account,
        showHiddenFiles = false
    )

    private suspend fun scan(path: String, account: String?) = scanner.scanFolder(
        path = path,
        supportedTypes = setOf(MediaType.IMAGE),
        sizeFilter = null,
        credentialsId = account,
        scanSubdirectories = false,
        showHiddenFiles = false,
        onProgress = null
    )

    @Test
    fun `two accounts that hold the same folder path each get their own account in the locations`() = runTest {
        coEvery { clientOne.listFiles("/Photos", null) } returns listing("/Photos")
        coEvery { clientTwo.listFiles("/Photos", null) } returns listing("/Photos")

        val first = scan("cloud://dropbox/Photos", "dbid:ONE").single().path
        val second = scan("cloud://dropbox/Photos", "dbid:TWO").single().path

        assertNotEquals(first, second)
        assertEquals("dbid:ONE", CloudLocations.accountOf(first))
        assertEquals("dbid:TWO", CloudLocations.accountOf(second))
        assertEquals(CloudLocations.parse(first)?.rest, CloudLocations.parse(second)?.rest)
    }

    @Test
    fun `a scan runs in the client of the account it was asked for and in no other`() = runTest {
        coEvery { clientTwo.listFiles("/Photos", null) } returns listing("/Photos")
        accountClients.acquire(CloudProvider.DROPBOX, "dbid:ONE")

        scan("cloud://dropbox/Photos", "dbid:TWO")

        coVerify(exactly = 1) { clientTwo.listFiles("/Photos", null) }
        coVerify(exactly = 0) { clientOne.listFiles(any(), any()) }
        coVerify(exactly = 0) { defaultClient.listFiles(any(), any()) }
    }

    @Test
    fun `an account-form path of the same account reaches the same resource`() = runTest {
        coEvery { clientOne.listFiles("/Photos", null) } returns listing("/Photos")

        val files = scan("cloud://dropbox~dbid%3AONE/Photos", null)

        assertTrue(files.single().path.startsWith("cloud://dropbox~dbid%3AONE/"))
    }

    @Test
    fun `a resource without an account keeps account-less locations and the default client`() = runTest {
        coEvery { defaultClient.listFiles("/Legacy", null) } returns listing("/Legacy")

        val files = scan("cloud://dropbox/Legacy", null)

        assertNull(CloudLocations.accountOf(files.single().path))
        coVerify(exactly = 1) { defaultClient.listFiles("/Legacy", null) }
    }

    private suspend fun count(path: String, account: String?) = scanner.getFileCount(
        path = path,
        supportedTypes = setOf(MediaType.IMAGE),
        sizeFilter = null,
        credentialsId = account,
        scanSubdirectories = false,
        showHiddenFiles = false
    )

    @Test
    fun `the file count of a cloud location is the number of files listed in it`() = runTest {
        coEvery { clientOne.listFiles("/Photos", null) } returns listing("/Photos", listOf("a.jpg", "b.jpg"))

        assertEquals(2, count("cloud://dropbox/Photos", "dbid:ONE"))
    }

    @Test
    fun `two accounts that hold the same folder path each count their own folder`() = runTest {
        coEvery { clientOne.listFiles("/Photos", null) } returns listing("/Photos")
        coEvery { clientTwo.listFiles("/Photos", null) } returns listing("/Photos", listOf("a.jpg", "b.jpg"))

        // Counted right after each other, so a listing cached under the account-less path would answer both.
        assertEquals(1, count("cloud://dropbox/Photos", "dbid:ONE"))
        assertEquals(2, count("cloud://dropbox/Photos", "dbid:TWO"))
    }

    @Test
    fun `google drive subfolder browse lists children in the resource account`() = runTest {
        coEvery { driveAlice.listFiles("sub-drive-1", null) } returns
            listingWithFolder("sub-drive-2", "Nested", "file-1", "a.jpg")

        val items = listDir("cloud://google_drive~alice%40example.com/sub-drive-1", "alice@example.com")

        assertEquals(2, items.size)
        assertTrue(items.all { CloudLocations.accountOf(it.path) == "alice@example.com" })
        assertTrue(items.any { it.isDirectory && it.path == "cloud://google_drive~alice%40example.com/sub-drive-2" })
        coVerify(exactly = 1) { driveAlice.listFiles("sub-drive-1", null) }
        coVerify(exactly = 0) { driveBob.listFiles(any(), any()) }
    }

    @Test
    fun `onedrive subfolder browse lists children in the resource account`() = runTest {
        coEvery { oneDriveCarol.listFiles("sub-od-1", null) } returns
            listingWithFolder("sub-od-2", "Trips", "od-file-1", "b.jpg")

        val items = listDir("cloud://onedrive~carol%40example.com/sub-od-1", "carol@example.com")

        assertEquals(2, items.size)
        assertTrue(items.all { CloudLocations.accountOf(it.path) == "carol@example.com" })
        assertTrue(items.any { !it.isDirectory && it.path == "cloud://onedrive~carol%40example.com/od-file-1" })
        coVerify(exactly = 1) { oneDriveCarol.listFiles("sub-od-1", null) }
    }

    @Test
    fun `dropbox nested subfolder preserves full path and does not collide with sibling root`() = runTest {
        coEvery { clientOne.listFiles("/Photos/Summer", null) } returns
            listingWithFolder("/Photos/Summer/Day1", "Day1", "/Photos/Summer/c.jpg", "c.jpg")
        coEvery { clientOne.listFiles("/Photos/Summer/Day1", null) } returns
            listing("/Photos/Summer/Day1", listOf("d.jpg"))

        val depth1 = listDir("cloud://dropbox~dbid%3AONE//Photos/Summer", "dbid:ONE")
        val depth2 = listDir("cloud://dropbox~dbid%3AONE//Photos/Summer/Day1", "dbid:ONE")

        assertEquals(2, depth1.size)
        assertEquals(1, depth2.size)
        assertEquals("dbid:ONE", CloudLocations.accountOf(depth2.single().path))
        coVerify(exactly = 1) { clientOne.listFiles("/Photos/Summer", null) }
        coVerify(exactly = 1) { clientOne.listFiles("/Photos/Summer/Day1", null) }
        coVerify(exactly = 0) { clientOne.listFiles("/Summer", null) }
    }

    @Test
    fun `account-less subfolder path uses caller credentialsId when provided`() = runTest {
        coEvery { driveAlice.listFiles("sub-drive-1", null) } returns listing("sub-drive-1", listOf("x.jpg"))

        val items = listDir("cloud://google_drive/sub-drive-1", "alice@example.com")

        assertEquals(1, items.size)
        assertEquals("alice@example.com", CloudLocations.accountOf(items.single().path))
        coVerify(exactly = 1) { driveAlice.listFiles("sub-drive-1", null) }
    }

    @Test
    fun `legacy account-less dropbox subfolder uses default client when no account owns it`() = runTest {
        coEvery { defaultClient.listFiles("/Legacy/Sub", null) } returns listing("/Legacy/Sub")

        val items = listDir("cloud://dropbox//Legacy/Sub", null)

        assertEquals(1, items.size)
        assertNull(CloudLocations.accountOf(items.single().path))
        coVerify(exactly = 1) { defaultClient.listFiles("/Legacy/Sub", null) }
    }

    @Test
    fun `single-account onedrive subfolder resolves account via owner resolver`() = runTest {
        coEvery { oneDriveCarol.listFiles("sub-od-1", null) } returns listing("sub-od-1")

        val items = listDir("cloud://onedrive/sub-od-1", null)

        assertEquals(1, items.size)
        assertEquals("carol@example.com", CloudLocations.accountOf(items.single().path))
        coVerify(exactly = 1) { oneDriveCarol.listFiles("sub-od-1", null) }
    }

    @Test
    fun `ambiguous account-less google drive subfolder fails with auth error instead of guessing`() = runTest {
        try {
            listDir("cloud://google_drive/sub-drive-1", null)
            fail("Expected IllegalStateException for ambiguous Google Drive account")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("Not authenticated"))
        }
        coVerify(exactly = 0) { driveAlice.listFiles(any(), any()) }
        coVerify(exactly = 0) { driveBob.listFiles(any(), any()) }
        coVerify(exactly = 0) { defaultDriveClient.listFiles(any(), any()) }
    }

    @Test
    fun `a failed listing throws from every read instead of answering with an empty folder`() = runTest {
        coEvery { clientOne.listFiles("/Photos", null) } returns CloudResult.Error("Unable to resolve host")

        val reads = listOf(
            runCatching { scan("cloud://dropbox/Photos", "dbid:ONE") },
            runCatching { listDir("cloud://dropbox/Photos", "dbid:ONE") },
            runCatching { count("cloud://dropbox/Photos", "dbid:ONE") },
        )

        assertTrue(reads.all { it.exceptionOrNull() is IOException })
    }

    @Test
    fun `an expired sign-in still fails with the message that raises the sign-in prompt`() = runTest {
        coEvery { clientOne.listFiles("/Photos", null) } returns CloudResult.Error("401 Unauthorized")

        val failure = runCatching { listDir("cloud://dropbox/Photos", "dbid:ONE") }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("Not authenticated"))
    }

    @Test
    fun `file count of a cloud subfolder lists its files instead of returning zero`() = runTest {
        coEvery { clientOne.listFiles("/Photos/Summer", null) } returns
            listing("/Photos/Summer", listOf("a.jpg", "b.jpg", "c.jpg"))

        assertEquals(3, count("cloud://dropbox~dbid%3AONE//Photos/Summer", "dbid:ONE"))
    }
}
