package com.sza.fastmediasorter.data.transfer

import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.core.capability.RemoteSourceId
import com.sza.fastmediasorter.domain.transfer.FileOperationErrorHandler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class UnifiedFileOperationHandlerDirectoryTest {

    private val errorHandler: FileOperationErrorHandler = mockk(relaxed = true)
    private val treeTransferManager: DirectoryTreeTransferManager = mockk(relaxed = true)

    private val localStrategy: FileOperationStrategy = mockk()
    private val smbStrategy: FileOperationStrategy = mockk()
    private val cloudStrategy: FileOperationStrategy = mockk()

    private lateinit var handler: UnifiedFileOperationHandler

    @Before
    fun setup() {
        // S1378: the space pre-flight asks the strategy how big the source tree is. Reporting
        // "cannot measure" keeps it on its proceed branch, so these routing assertions are unchanged.
        coEvery { localStrategy.getDirectoryInfo(any()) } returns
            Result.failure(UnsupportedOperationException("not measured in this test"))
        coEvery { smbStrategy.getDirectoryInfo(any()) } returns
            Result.failure(UnsupportedOperationException("not measured in this test"))
        coEvery { cloudStrategy.getDirectoryInfo(any()) } returns
            Result.failure(UnsupportedOperationException("not measured in this test"))
        handler = UnifiedFileOperationHandler(
            errorHandler = errorHandler,
            operationStrategies = mapOf(
                "local" to localStrategy,
                "smb" to smbStrategy,
                "cloud" to cloudStrategy,
            ),
            // S0391: all sources enabled so existing local/smb directory-routing assertions still run.
            remoteSourceGate = mockk<RemoteSourceAvailabilityGate> {
                every { isEnabled(any<RemoteSourceId>()) } returns true
                every { anyCloudEnabled() } returns true
            },
            directoryTreeTransferManager = treeTransferManager,
            // S1378: an unmeasurable destination is the "proceed" branch, so the fit check stays out
            // of the way of these assertions, which are about routing, not capacity.
            getDestinationFreeSpace = mockk {
                coEvery { this@mockk(any()) } returns null
            },
        )
    }

    // ---- deleteDirectory ----

    @Test
    fun `deleteDirectory delegates to local strategy`() = runTest {
        coEvery { localStrategy.deleteDirectory("/storage/Folder", any()) } returns Result.success(3)

        val result = handler.executeDeleteDirectory("/storage/Folder")
        assertTrue(result.isSuccess)
        assertEquals(3, result.getOrThrow())
    }

    @Test
    fun `deleteDirectory delegates to smb strategy`() = runTest {
        coEvery { smbStrategy.deleteDirectory("smb://server/share/dir", any()) } returns Result.success(10)

        val result = handler.executeDeleteDirectory("smb://server/share/dir")
        assertTrue(result.isSuccess)
        assertEquals(10, result.getOrThrow())
    }

    // ---- renameDirectory ----

    @Test
    fun `renameDirectory computes new path and delegates`() = runTest {
        coEvery { localStrategy.renameDirectory("/storage/Old", "/storage/New") } returns Result.success("/storage/New")

        val result = handler.executeRenameDirectory("/storage/Old", "New")
        assertTrue(result.isSuccess)
        assertEquals("/storage/New", result.getOrThrow())
    }

    // ---- copyDirectory ----

    @Test
    fun `copyDirectory same protocol delegates to strategy`() = runTest {
        coEvery { localStrategy.copyDirectory("/a/src", "/a/dst/src", any()) } returns Result.success(5)

        val result = handler.executeCopyDirectory("/a/src", "/a/dst")
        assertTrue(result.isSuccess)
        assertEquals(5, result.getOrThrow())
        coVerify { localStrategy.copyDirectory("/a/src", "/a/dst/src", any()) }
    }

    // S1325: cross-protocol used to be refused here; it now runs through the tree transfer manager.
    @Test
    fun `copyDirectory cross-protocol delegates to the tree transfer manager`() = runTest {
        coEvery { treeTransferManager.copyTree("/local/dir", "smb://server/share/dir", any()) } returns
            Result.success(4)

        val result = handler.executeCopyDirectory("/local/dir", "smb://server/share")

        assertTrue(result.isSuccess)
        assertEquals(4, result.getOrThrow())
        coVerify(exactly = 0) { localStrategy.copyDirectory(any(), any(), any()) }
    }

    // ---- moveDirectory ----

    @Test
    fun `moveDirectory same protocol delegates to strategy`() = runTest {
        coEvery { smbStrategy.moveDirectory("smb://s/a", "smb://s/b/a", any()) } returns Result.success(7)

        val result = handler.executeMoveDirectory("smb://s/a", "smb://s/b")
        assertTrue(result.isSuccess)
        assertEquals(7, result.getOrThrow())
    }

    @Test
    fun `moveDirectory cross-protocol delegates to the tree transfer manager`() = runTest {
        coEvery { treeTransferManager.moveTree("smb://s/dir", "/local/dest/dir", any()) } returns
            Result.success(9)

        val result = handler.executeMoveDirectory("smb://s/dir", "/local/dest")

        assertTrue(result.isSuccess)
        assertEquals(9, result.getOrThrow())
        coVerify(exactly = 0) { smbStrategy.moveDirectory(any(), any(), any()) }
    }

    // ---- protocol key resolution ----

    @Test
    fun `createDirectory routes both cloud double-slash and legacy single-slash to cloud strategy`() = runTest {
        val canonical = "cloud://google_drive/folderId/test_media"
        val legacy = "cloud:/google_drive/folderId/test_media"
        coEvery { cloudStrategy.createDirectory(canonical) } returns Result.success(Unit)
        coEvery { cloudStrategy.createDirectory(legacy) } returns Result.success(Unit)

        assertTrue(handler.executeCreateDirectory(canonical).isSuccess)
        assertTrue(handler.executeCreateDirectory(legacy).isSuccess)
        coVerify(exactly = 1) { cloudStrategy.createDirectory(canonical) }
        coVerify(exactly = 1) { cloudStrategy.createDirectory(legacy) }
        coVerify(exactly = 0) { localStrategy.createDirectory(any()) }
    }

    @Test
    fun `renameDirectory deleteDirectory and createTextFile route legacy cloud single-slash to cloud strategy`() =
        runTest {
            val legacyDir = "cloud:/onedrive/folderId"
            val renamedDir = "cloud:/onedrive/NewName"
            coEvery { cloudStrategy.renameDirectory(legacyDir, renamedDir) } returns Result.success(renamedDir)
            coEvery { cloudStrategy.deleteDirectory(legacyDir, any()) } returns Result.success(2)
            coEvery {
                cloudStrategy.createTextFile("cloud:/dropbox/Notes", "note.txt", "", 1L)
            } returns Result.success("/staging/1_note.txt")

            assertEquals(renamedDir, handler.executeRenameDirectory(legacyDir, "NewName").getOrThrow())
            assertEquals(2, handler.executeDeleteDirectory(legacyDir).getOrThrow())
            assertEquals(
                "/staging/1_note.txt",
                handler.executeCreateTextFile("cloud:/dropbox/Notes", "note.txt", 1L).getOrThrow(),
            )
            coVerify(exactly = 0) { localStrategy.renameDirectory(any(), any()) }
            coVerify(exactly = 0) { localStrategy.deleteDirectory(any(), any()) }
            coVerify(exactly = 0) { localStrategy.createTextFile(any(), any(), any(), any()) }
        }

    @Test
    fun `getStrategy throws for unregistered protocol`() = runTest {
        // sftp strategy not registered
        val result = handler.executeDeleteDirectory("sftp://host/path")
        assertTrue(result.isFailure)
    }
}
