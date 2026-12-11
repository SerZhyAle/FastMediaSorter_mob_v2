package com.sza.fastmediasorter.data.cloud

import com.dropbox.core.NetworkIOException
import com.dropbox.core.util.IOUtil
import com.dropbox.core.v2.files.CommitInfo
import com.dropbox.core.v2.files.DbxUserFilesRequests
import com.dropbox.core.v2.files.FileMetadata
import com.dropbox.core.v2.files.UploadBuilder
import com.dropbox.core.v2.files.UploadSessionAppendError
import com.dropbox.core.v2.files.UploadSessionAppendErrorException
import com.dropbox.core.v2.files.UploadSessionAppendV2Uploader
import com.dropbox.core.v2.files.UploadSessionCursor
import com.dropbox.core.v2.files.UploadSessionFinishError
import com.dropbox.core.v2.files.UploadSessionFinishErrorException
import com.dropbox.core.v2.files.UploadSessionFinishUploader
import com.dropbox.core.v2.files.UploadSessionOffsetError
import com.dropbox.core.v2.files.UploadSessionStartResult
import com.dropbox.core.v2.files.UploadSessionStartUploader
import com.dropbox.core.v2.files.WriteConflictError
import com.dropbox.core.v2.files.WriteError
import com.dropbox.core.v2.files.WriteMode
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Unit tests for [DropboxUploadSessionHelper] covering CLOUD-SOURCES 0.1 rule 4 routing across
 * the 150 MiB threshold, chunked session offsets, unknown-size fallback, chunk retry/offset
 * recovery, and non-retryable conflict propagation.
 */
class DropboxUploadSessionHelperTest {

    @Test
    fun `upload uses single uploadBuilder when fileSize is at or below threshold`() = runTest {
        val payload = ByteArray(TEST_THRESHOLD_BYTES.toInt()) { it.toByte() }
        val expectedMetadata = mockk<FileMetadata>()
        val files = mockk<DbxUserFilesRequests>()
        val builder = mockk<UploadBuilder>()
        val received = ByteArrayOutputStream()
        val progressUpdates = mutableListOf<TransferProgress>()

        every { files.uploadBuilder(TEST_PATH) } returns builder
        every { builder.withMode(WriteMode.ADD) } returns builder
        every { builder.withAutorename(false) } returns builder
        every { builder.uploadAndFinish(any<InputStream>(), any<IOUtil.ProgressListener>()) } answers {
            val bytes = firstArg<InputStream>().readBytes()
            received.write(bytes)
            secondArg<IOUtil.ProgressListener>().onProgress(bytes.size.toLong())
            expectedMetadata
        }

        val helper = newHelper()
        val request = DropboxUploadRequest(
            filePath = TEST_PATH,
            writeMode = WriteMode.ADD,
            fileSize = payload.size.toLong(),
            progressCallback = { progressUpdates.add(it) }
        )
        val result = helper.upload(files, request, ByteArrayInputStream(payload))

        assertSame(expectedMetadata, result)
        assertArrayEquals(payload, received.toByteArray())
        assertEquals(listOf(TransferProgress(payload.size.toLong(), payload.size.toLong())), progressUpdates)
        verify(exactly = 0) { files.uploadSessionStart() }
    }

    @Test
    fun `upload uses chunked session above threshold with partial tail chunk`() = runTest {
        val payload = ByteArray(PARTIAL_TAIL_PAYLOAD_BYTES) { (it + 1).toByte() }
        val expectedMetadata = mockk<FileMetadata>()
        val files = mockk<DbxUserFilesRequests>()
        val startUploader = mockk<UploadSessionStartUploader>()
        val appendUploader = mockk<UploadSessionAppendV2Uploader>()
        val finishUploader = mockk<UploadSessionFinishUploader>()
        val reassembled = ByteArrayOutputStream()
        val appendCursors = mutableListOf<UploadSessionCursor>()
        val finishCursorSlot = slot<UploadSessionCursor>()
        val commitInfoSlot = slot<CommitInfo>()
        val progressUpdates = mutableListOf<TransferProgress>()

        every { files.uploadSessionStart() } returns startUploader
        every { startUploader.uploadAndFinish(any<InputStream>(), any<IOUtil.ProgressListener>()) } answers {
            val bytes = firstArg<InputStream>().readBytes()
            reassembled.write(bytes)
            secondArg<IOUtil.ProgressListener>().onProgress(bytes.size.toLong())
            UploadSessionStartResult(TEST_SESSION_ID)
        }
        every { files.uploadSessionAppendV2(capture(appendCursors)) } returns appendUploader
        every { appendUploader.uploadAndFinish(any<InputStream>(), any<IOUtil.ProgressListener>()) } answers {
            val bytes = firstArg<InputStream>().readBytes()
            reassembled.write(bytes)
            secondArg<IOUtil.ProgressListener>().onProgress(bytes.size.toLong())
            null
        }
        every {
            files.uploadSessionFinish(capture(finishCursorSlot), capture(commitInfoSlot))
        } returns finishUploader
        every { finishUploader.uploadAndFinish(any<InputStream>(), any<IOUtil.ProgressListener>()) } answers {
            val bytes = firstArg<InputStream>().readBytes()
            reassembled.write(bytes)
            secondArg<IOUtil.ProgressListener>().onProgress(bytes.size.toLong())
            expectedMetadata
        }

        val helper = newHelper()
        val request = DropboxUploadRequest(
            filePath = TEST_PATH,
            writeMode = WriteMode.OVERWRITE,
            fileSize = payload.size.toLong(),
            progressCallback = { progressUpdates.add(it) }
        )
        val result = helper.upload(files, request, ByteArrayInputStream(payload))

        assertSame(expectedMetadata, result)
        assertArrayEquals(payload, reassembled.toByteArray())
        assertEquals(listOf(TEST_CHUNK_BYTES.toLong()), appendCursors.map { it.offset })
        assertEquals(TEST_SESSION_ID, finishCursorSlot.captured.sessionId)
        assertEquals((TEST_CHUNK_BYTES * 2).toLong(), finishCursorSlot.captured.offset)
        assertEquals(TEST_PATH, commitInfoSlot.captured.path)
        assertEquals(WriteMode.OVERWRITE, commitInfoSlot.captured.mode)
        assertFalse(commitInfoSlot.captured.autorename)
        assertEquals(payload.size.toLong(), progressUpdates.last().bytesTransferred)
        verify(exactly = 0) { files.uploadBuilder(any()) }
    }

    @Test
    fun `upload uses empty finish chunk when payload is exact multiple of chunk size`() = runTest {
        val payload = ByteArray(EXACT_MULTIPLE_PAYLOAD_BYTES) { it.toByte() }
        val expectedMetadata = mockk<FileMetadata>()
        val files = mockk<DbxUserFilesRequests>()
        val startUploader = mockk<UploadSessionStartUploader>()
        val appendUploader = mockk<UploadSessionAppendV2Uploader>()
        val finishUploader = mockk<UploadSessionFinishUploader>()
        val reassembled = ByteArrayOutputStream()
        val finishChunkSizes = mutableListOf<Int>()
        val finishCursorSlot = slot<UploadSessionCursor>()

        every { files.uploadSessionStart() } returns startUploader
        every { startUploader.uploadAndFinish(any<InputStream>()) } answers {
            reassembled.write(firstArg<InputStream>().readBytes())
            UploadSessionStartResult(TEST_SESSION_ID)
        }
        every { files.uploadSessionAppendV2(any()) } returns appendUploader
        every { appendUploader.uploadAndFinish(any<InputStream>()) } answers {
            reassembled.write(firstArg<InputStream>().readBytes())
            null
        }
        every { files.uploadSessionFinish(capture(finishCursorSlot), any()) } returns finishUploader
        every { finishUploader.uploadAndFinish(any<InputStream>()) } answers {
            val bytes = firstArg<InputStream>().readBytes()
            finishChunkSizes.add(bytes.size)
            reassembled.write(bytes)
            expectedMetadata
        }

        val helper = newHelper()
        val request = DropboxUploadRequest(
            filePath = TEST_PATH,
            writeMode = WriteMode.ADD,
            fileSize = payload.size.toLong(),
            progressCallback = null
        )
        val result = helper.upload(files, request, ByteArrayInputStream(payload))

        assertSame(expectedMetadata, result)
        assertArrayEquals(payload, reassembled.toByteArray())
        assertEquals(listOf(0), finishChunkSizes)
        assertEquals(payload.size.toLong(), finishCursorSlot.captured.offset)
        verify(exactly = 2) { files.uploadSessionAppendV2(any()) }
    }

    @Test
    fun `upload with unknown size uses single call below chunk size and session at chunk size`() = runTest {
        val smallPayload = ByteArray(TEST_CHUNK_BYTES - 1) { it.toByte() }
        val expectedMetadata = mockk<FileMetadata>()
        val filesSmall = mockk<DbxUserFilesRequests>()
        val builder = mockk<UploadBuilder>()
        every { filesSmall.uploadBuilder(TEST_PATH) } returns builder
        every { builder.withMode(WriteMode.ADD) } returns builder
        every { builder.withAutorename(false) } returns builder
        every { builder.uploadAndFinish(any<InputStream>()) } returns expectedMetadata

        val helper = newHelper()
        val smallResult = helper.upload(
            filesSmall,
            DropboxUploadRequest(TEST_PATH, WriteMode.ADD, 0L, null),
            ByteArrayInputStream(smallPayload)
        )
        assertSame(expectedMetadata, smallResult)
        verify(exactly = 0) { filesSmall.uploadSessionStart() }

        val largePayload = ByteArray(TEST_CHUNK_BYTES + 2) { it.toByte() }
        val filesLarge = mockk<DbxUserFilesRequests>()
        val startUploader = mockk<UploadSessionStartUploader>()
        val finishUploader = mockk<UploadSessionFinishUploader>()
        val reassembled = ByteArrayOutputStream()
        every { filesLarge.uploadSessionStart() } returns startUploader
        every { startUploader.uploadAndFinish(any<InputStream>()) } answers {
            reassembled.write(firstArg<InputStream>().readBytes())
            UploadSessionStartResult(TEST_SESSION_ID)
        }
        every { filesLarge.uploadSessionFinish(any(), any()) } returns finishUploader
        every { finishUploader.uploadAndFinish(any<InputStream>()) } answers {
            reassembled.write(firstArg<InputStream>().readBytes())
            expectedMetadata
        }

        val largeResult = helper.upload(
            filesLarge,
            DropboxUploadRequest(TEST_PATH, WriteMode.ADD, 0L, null),
            ByteArrayInputStream(largePayload)
        )
        assertSame(expectedMetadata, largeResult)
        assertArrayEquals(largePayload, reassembled.toByteArray())
        verify(exactly = 0) { filesLarge.uploadBuilder(any()) }
    }

    @Test
    fun `upload retries buffered chunk on NetworkIOException and recovers on incorrectOffset`() = runTest {
        val payload = ByteArray(PARTIAL_TAIL_PAYLOAD_BYTES) { (it + 3).toByte() }
        val expectedMetadata = mockk<FileMetadata>()
        val files = mockk<DbxUserFilesRequests>()
        val startUploader = mockk<UploadSessionStartUploader>()
        val appendUploader = mockk<UploadSessionAppendV2Uploader>()
        val finishUploader = mockk<UploadSessionFinishUploader>()
        val reassembled = ByteArrayOutputStream()
        var appendAttempts = 0

        every { files.uploadSessionStart() } returns startUploader
        every { startUploader.uploadAndFinish(any<InputStream>()) } answers {
            reassembled.write(firstArg<InputStream>().readBytes())
            UploadSessionStartResult(TEST_SESSION_ID)
        }
        every { files.uploadSessionAppendV2(any()) } returns appendUploader
        every { appendUploader.uploadAndFinish(any<InputStream>()) } answers {
            val chunkBytes = firstArg<InputStream>().readBytes()
            appendAttempts++
            if (appendAttempts == 1) {
                // Simulate server accepting the chunk before the response dropped.
                reassembled.write(chunkBytes)
                throw NetworkIOException(IOException("connection reset"))
            }
            val correctOffset = (TEST_CHUNK_BYTES * 2).toLong()
            throw UploadSessionAppendErrorException(
                "files/upload_session/append_v2",
                "req-2",
                null,
                UploadSessionAppendError.incorrectOffset(UploadSessionOffsetError(correctOffset))
            )
        }
        every { files.uploadSessionFinish(any(), any()) } returns finishUploader
        every { finishUploader.uploadAndFinish(any<InputStream>()) } answers {
            reassembled.write(firstArg<InputStream>().readBytes())
            expectedMetadata
        }

        val helper = newHelper()
        val result = helper.upload(
            files,
            DropboxUploadRequest(TEST_PATH, WriteMode.ADD, payload.size.toLong(), null),
            ByteArrayInputStream(payload)
        )

        assertSame(expectedMetadata, result)
        assertEquals(2, appendAttempts)
        assertArrayEquals(payload, reassembled.toByteArray())
    }

    @Test
    fun `upload does not retry finish conflict and propagates UploadSessionFinishErrorException`() = runTest {
        val payload = ByteArray(TEST_CHUNK_BYTES + 2) { it.toByte() }
        val files = mockk<DbxUserFilesRequests>()
        val startUploader = mockk<UploadSessionStartUploader>()
        val finishUploader = mockk<UploadSessionFinishUploader>()
        var finishAttempts = 0

        every { files.uploadSessionStart() } returns startUploader
        every { startUploader.uploadAndFinish(any<InputStream>()) } answers {
            firstArg<InputStream>().readBytes()
            UploadSessionStartResult(TEST_SESSION_ID)
        }
        every { files.uploadSessionFinish(any(), any()) } returns finishUploader
        every { finishUploader.uploadAndFinish(any<InputStream>()) } answers {
            finishAttempts++
            throw UploadSessionFinishErrorException(
                "files/upload_session/finish",
                "req-conflict",
                null,
                UploadSessionFinishError.path(WriteError.conflict(WriteConflictError.FILE))
            )
        }

        val helper = newHelper()
        val caught = runCatching {
            // Unknown size: a known 10 bytes sits under TEST_THRESHOLD_BYTES and never opens the session
            // whose finish this test refuses; a stream past one slice does, with no append in between.
            helper.upload(
                files,
                DropboxUploadRequest(TEST_PATH, WriteMode.ADD, 0L, null),
                ByteArrayInputStream(payload)
            )
        }.exceptionOrNull()

        assertTrue(caught is UploadSessionFinishErrorException)
        val finishErr = (caught as UploadSessionFinishErrorException).errorValue
        assertTrue(finishErr.isPath && finishErr.pathValue.isConflict)
        assertEquals(1, finishAttempts)
    }

    private fun newHelper(): DropboxUploadSessionHelper = DropboxUploadSessionHelper(
        simpleUploadMaxBytes = TEST_THRESHOLD_BYTES,
        chunkSizeBytes = TEST_CHUNK_BYTES,
        retryMaxAttempts = TEST_RETRY_ATTEMPTS,
        retryDelayMs = 0L
    )

    companion object {
        private const val TEST_PATH = "/Movies/clip.mp4"
        private const val TEST_SESSION_ID = "session-123"
        private const val TEST_THRESHOLD_BYTES = 16L
        private const val TEST_CHUNK_BYTES = 8
        private const val PARTIAL_TAIL_PAYLOAD_BYTES = 20
        private const val EXACT_MULTIPLE_PAYLOAD_BYTES = 24
        private const val TEST_RETRY_ATTEMPTS = 3
    }
}
