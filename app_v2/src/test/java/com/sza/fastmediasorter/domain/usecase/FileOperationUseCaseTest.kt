package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.cloud.CloudFileOperationHandler
import com.sza.fastmediasorter.data.network.FtpFileOperationHandler
import com.sza.fastmediasorter.data.network.SftpFileOperationHandler
import com.sza.fastmediasorter.data.network.SmbFileOperationHandler
import com.sza.fastmediasorter.data.transfer.strategy.LocalOperationStrategy
import com.sza.fastmediasorter.domain.model.WearFileTransferAck
import com.sza.fastmediasorter.domain.model.WearFileTransferItem
import com.sza.fastmediasorter.domain.model.WearFileTransferOutcome
import com.sza.fastmediasorter.domain.model.WearFileTransferState
import com.sza.fastmediasorter.domain.repository.WearFileTransferRepository
import com.sza.fastmediasorter.service.WearSyncEvents
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * JVM coverage for [FileOperationUseCase] protocol routing (executeInternal dispatch) and the
 * operation-history accessors. Local filesystem operations route to internal Local* ops which call
 * MediaStoreNotifier (Android) - those branches are covered by the dedicated Local*OperationTests.
 * Here only network/cloud paths are driven, dispatching to mocked handlers.
 */
class FileOperationUseCaseTest {

    private val context = mockk<Context>(relaxed = true)
    private val smbHandler = mockk<SmbFileOperationHandler>()
    private val sftpHandler = mockk<SftpFileOperationHandler>()
    private val ftpHandler = mockk<FtpFileOperationHandler>()
    private val cloudHandler = mockk<CloudFileOperationHandler>()
    private val localStrategy = mockk<LocalOperationStrategy>(relaxed = true)
    private val reachabilityChecker = mockk<HostReachabilityChecker>()

    // S1861: a real StateFlow rather than a relaxed mock - the watch branch suspends on the queue
    // snapshot, so a mock returning null there would hang the test instead of failing it.
    private val wearTransfers = MutableStateFlow(WearFileTransferState())
    private val wearTransferRepository = mockk<WearFileTransferRepository>(relaxed = true).also {
        every { it.transfers } returns wearTransfers
    }
    private lateinit var useCase: FileOperationUseCase

    @Before
    fun setup() {
        // Default to reachable so protocol-routing tests exercise the dispatch path, not the probe.
        coEvery { reachabilityChecker.isReachable(any(), any(), any()) } returns true
        useCase = FileOperationUseCase(
            context, smbHandler, sftpHandler, ftpHandler, cloudHandler, localStrategy,
            mockk(relaxed = true), reachabilityChecker, mockk(relaxed = true), wearTransferRepository,
            mockk(relaxed = true),
            // A real thread pool, not a test dispatcher: these tests were written against off-test-thread
            // execution, and the S3360 watch-move test paces its acknowledging loop around that threading.
            Dispatchers.Default,
        )
    }

    private fun netFile(path: String): File = object : File(path) {
        override fun getPath(): String = path
    }

    private fun copyOp(source: String, dest: String) = FileOperation.Copy(
        sources = listOf(netFile(source)),
        destination = netFile(dest),
        overwrite = true,
    )

    // S3360: a real file on disk, because the watch-move tests assert on whether it survives.
    private fun moveOp(source: File, dest: String) = FileOperation.Move(
        sources = listOf(source),
        destination = netFile(dest),
        overwrite = true,
    )

    @Test
    fun `cloud path routes to cloud handler`() = runTest {
        val expected = FileOperationResult.Success(1, copyOp("cloud://x/a", "cloud://x/b"))
        coEvery { cloudHandler.executeCopy(any(), any()) } returns expected

        val result = useCase.execute(copyOp("cloud://x/a.jpg", "cloud://x/dest"))

        assertEquals(expected, result)
        coVerify { cloudHandler.executeCopy(any(), any()) }
    }

    @Test
    fun `move progress counts files in start order when source indexes arrive out of order`() = runTest {
        val operation = FileOperation.Move(
            sources = listOf(netFile("cloud://x/first"), netFile("cloud://x/second")),
            destination = netFile("cloud://x/dest"),
            overwrite = true,
        )
        coEvery { cloudHandler.executeMove(operation, any()) } coAnswers {
            val callback = checkNotNull(secondArg<ByteProgressCallback?>())
            callback.onFileStarted(2, "second", 2)
            callback.onFileCompleted(0L)
            callback.onFileStarted(1, "first", 2)
            callback.onFileCompleted(0L)
            FileOperationResult.Success(2, operation)
        }

        val progress = useCase.executeWithProgress(operation).toList()
            .filterIsInstance<FileOperationProgress.Processing>()

        assertEquals(listOf(0, 0, 1, 1), progress.map { it.currentIndex })
        assertEquals(listOf(2, 2, 2, 2), progress.map { it.totalFiles })
    }

    @Test
    fun `smb path routes to smb handler`() = runTest {
        coEvery { smbHandler.executeCopy(any(), any()) } returns
            FileOperationResult.Success(1, copyOp("smb://h/s/a", "smb://h/s/b"))

        useCase.execute(copyOp("smb://h/s/a.jpg", "smb://h/s/dest"))

        coVerify { smbHandler.executeCopy(any(), any()) }
    }

    @Test
    fun `sftp path routes to sftp handler`() = runTest {
        coEvery { sftpHandler.executeCopy(any(), any()) } returns
            FileOperationResult.Success(1, copyOp("sftp://h/a", "sftp://h/b"))

        useCase.execute(copyOp("sftp://h/a.jpg", "sftp://h/dest"))

        coVerify { sftpHandler.executeCopy(any(), any()) }
    }

    @Test
    fun `ftp path routes to ftp handler`() = runTest {
        coEvery { ftpHandler.executeCopy(any(), any()) } returns
            FileOperationResult.Success(1, copyOp("ftp://h/a", "ftp://h/b"))

        useCase.execute(copyOp("ftp://h/a.jpg", "ftp://h/dest"))

        coVerify { ftpHandler.executeCopy(any(), any()) }
    }

    @Test
    fun `mixed smb and sftp prefers smb when destination is smb`() = runTest {
        coEvery { smbHandler.executeCopy(any(), any()) } returns
            FileOperationResult.Success(1, copyOp("sftp://h/a", "smb://h/s/b"))

        // source SFTP, destination SMB -> SMB handler wins.
        useCase.execute(copyOp("sftp://h/a.jpg", "smb://h/s/dest"))

        coVerify { smbHandler.executeCopy(any(), any()) }
        coVerify(exactly = 0) { sftpHandler.executeCopy(any(), any()) }
    }

    @Test
    fun `cloud delete routes to cloud handler`() = runTest {
        coEvery { cloudHandler.executeDelete(any()) } returns
            FileOperationResult.Success(1, FileOperation.Delete(emptyList()))

        useCase.execute(FileOperation.Delete(listOf(netFile("cloud://x/a.jpg"))))

        coVerify { cloudHandler.executeDelete(any()) }
    }

    @Test
    fun `S1025 unreachable smb destination aborts before dispatch`() = runTest {
        coEvery { reachabilityChecker.isReachable(any(), any(), any()) } returns false

        val result = useCase.execute(copyOp("smb://h/s/a.jpg", "smb://downhost/s/dest"))

        assertTrue(result is FileOperationResult.Failure)
        assertEquals(R.string.transfer_destination_unreachable, (result as FileOperationResult.Failure).errorRes)
        // Aborted before the per-file loop: no handler was invoked.
        coVerify(exactly = 0) { smbHandler.executeCopy(any(), any()) }
    }

    @Test
    fun `S1025 probe parses host and port from smb destination`() = runTest {
        coEvery { reachabilityChecker.isReachable(any(), any(), any()) } returns false

        useCase.execute(copyOp("smb://h/s/a.jpg", "smb://nas.local:1445/s/dest"))

        coVerify { reachabilityChecker.isReachable("nas.local", 1445, any()) }
    }

    @Test
    fun `S1025 reachable smb destination proceeds to handler`() = runTest {
        coEvery { smbHandler.executeCopy(any(), any()) } returns
            FileOperationResult.Success(1, copyOp("smb://h/s/a", "smb://h/s/b"))

        useCase.execute(copyOp("smb://h/s/a.jpg", "smb://h/s/dest"))

        coVerify { reachabilityChecker.isReachable(any(), any(), any()) }
        coVerify { smbHandler.executeCopy(any(), any()) }
    }

    @Test
    fun `S1025 cloud destination is not probed`() = runTest {
        coEvery { cloudHandler.executeCopy(any(), any()) } returns
            FileOperationResult.Success(1, copyOp("cloud://x/a", "cloud://x/b"))

        useCase.execute(copyOp("cloud://x/a.jpg", "cloud://x/dest"))

        coVerify(exactly = 0) { reachabilityChecker.isReachable(any(), any(), any()) }
    }

    @Test
    fun `S1025 delete has no destination and is not probed`() = runTest {
        coEvery { smbHandler.executeDelete(any()) } returns
            FileOperationResult.Success(1, FileOperation.Delete(emptyList()))

        useCase.execute(FileOperation.Delete(listOf(netFile("smb://h/s/a.jpg"))))

        coVerify(exactly = 0) { reachabilityChecker.isReachable(any(), any(), any()) }
    }

    @Test
    fun `S1861 wear destination routes to the watch queue instead of the local branch`() = runTest {
        // S2073: match all 4 params - production computes a fresh random requestId per call
        // (WearWatchFileOperation.kt), so a 2-arg stub bakes that default in as a literal eq()
        // at registration time and never matches, silently falling back to relaxed-mock defaults.
        every { wearTransferRepository.enqueue(any(), any(), any(), any()) } answers {
            wearTransfers.value = WearFileTransferState(
                listOf(
                    WearFileTransferItem(
                        id = "t1",
                        sourcePath = "/sd/a.jpg",
                        displayName = "a.jpg",
                        outcome = WearFileTransferOutcome.SUCCEEDED
                    )
                )
            )
            "t1"
        }

        val result = useCase.execute(copyOp("/sd/a.jpg", "wear://watch"))

        assertTrue(result is FileOperationResult.Success)
        coVerify(exactly = 0) { smbHandler.executeCopy(any(), any()) }
        coVerify(exactly = 0) { cloudHandler.executeCopy(any(), any()) }
    }

    @Test
    fun `S1861 a refused watch transfer is reported as a failure, not a silent success`() = runTest {
        // S2073: match all 4 params - production computes a fresh random requestId per call
        // (WearWatchFileOperation.kt), so a 2-arg stub bakes that default in as a literal eq()
        // at registration time and never matches, silently falling back to relaxed-mock defaults.
        every { wearTransferRepository.enqueue(any(), any(), any(), any()) } answers {
            wearTransfers.value = WearFileTransferState(
                listOf(
                    WearFileTransferItem(
                        id = "t2",
                        sourcePath = "/sd/big.mp4",
                        displayName = "big.mp4",
                        outcome = WearFileTransferOutcome.TOO_LARGE
                    )
                )
            )
            "t2"
        }

        val result = useCase.execute(copyOp("/sd/big.mp4", "wear://watch"))

        assertTrue(result is FileOperationResult.Failure)
    }

    @Test
    fun `S3360 a move to the watch keeps the phone original while the save is unconfirmed`() = runTest {
        val source = File.createTempFile("s3360-unconfirmed", ".jpg").apply { writeText("x") }
        every { wearTransferRepository.enqueue(any(), any(), any(), any()) } answers {
            wearTransfers.value = watchQueueWith("t3", source, WearFileTransferOutcome.SUCCEEDED)
            "t3"
        }

        val result = useCase.execute(moveOp(source, "wear://watch"))

        assertTrue(result is FileOperationResult.Failure)
        assertTrue("an unconfirmed move must leave the only copy on the phone", source.exists())
        source.delete()
    }

    @Test
    fun `S3360 a move to the watch removes the phone original once the watch confirms the save`() = runTest {
        val source = File.createTempFile("s3360-confirmed", ".jpg").apply { writeText("x") }
        val requestId = slot<String>()
        every { wearTransferRepository.enqueue(any(), any(), any(), capture(requestId)) } answers {
            wearTransfers.value = watchQueueWith("t4", source, WearFileTransferOutcome.SUCCEEDED)
            "t4"
        }
        // The watch answers only a transfer the phone has already announced, so the emission waits
        // for the id the operation generated rather than for a fixed instant: the use case reaches
        // its first suspension point before enqueue, which lets virtual time run past one tick.
        // backgroundScope, so a run where the id never arrives ends with the assertions rather than
        // with this loop.
        backgroundScope.launch {
            while (!requestId.isCaptured) {
                delay(1)
            }
            WearSyncEvents.emitFileTransferAck(
                WearFileTransferAck(requestId.captured, WearFileTransferAck.OUTCOME_SAVED)
            )
        }

        val result = useCase.execute(moveOp(source, "wear://watch"))

        assertTrue(result is FileOperationResult.Success)
        assertFalse("a confirmed move removes the phone original", source.exists())
    }

    private fun watchQueueWith(id: String, source: File, outcome: WearFileTransferOutcome) =
        WearFileTransferState(
            listOf(
                WearFileTransferItem(
                    id = id,
                    sourcePath = source.absolutePath,
                    displayName = source.name,
                    outcome = outcome
                )
            )
        )

    @Test
    fun `S1861 renaming on the watch is refused rather than routed to local rename`() = runTest {
        val result = useCase.execute(
            FileOperation.Rename(netFile("wear://watch/a.jpg"), "b.jpg")
        )

        assertTrue(result is FileOperationResult.Failure)
    }
}
