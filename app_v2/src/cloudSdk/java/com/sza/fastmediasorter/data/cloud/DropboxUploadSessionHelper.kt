package com.sza.fastmediasorter.data.cloud

import com.dropbox.core.DbxUploader
import com.dropbox.core.util.IOUtil
import com.dropbox.core.v2.files.CommitInfo
import com.dropbox.core.v2.files.DbxUserFilesRequests
import com.dropbox.core.v2.files.FileMetadata
import com.dropbox.core.v2.files.UploadSessionAppendErrorException
import com.dropbox.core.v2.files.UploadSessionCursor
import com.dropbox.core.v2.files.UploadSessionFinishErrorException
import com.dropbox.core.v2.files.WriteMode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.InputStream

/** Parameters for a single Dropbox file upload routed by [DropboxUploadSessionHelper]. */
internal data class DropboxUploadRequest(
    val filePath: String,
    val writeMode: WriteMode,
    val fileSize: Long,
    val progressCallback: ((TransferProgress) -> Unit)?
)

/**
 * Handles Dropbox uploads across the 150 MiB single-request API limit per CLOUD-SOURCES 0.1 rule 4.
 *
 * Known sizes up to 150 MiB stream through a single `/2/files/upload` call without buffering or
 * retrying a consumed stream. Files above 150 MiB (and unknown-size streams reaching one slice)
 * use `uploadSessionStart` / `uploadSessionAppendV2` / `uploadSessionFinish` in 4 MiB slices so
 * each buffered chunk can retry cleanly on transient transport/429/5xx errors without corrupting
 * the caller's stream.
 */
internal class DropboxUploadSessionHelper(
    private val simpleUploadMaxBytes: Long = SIMPLE_UPLOAD_MAX_BYTES,
    private val chunkSizeBytes: Int = CHUNK_SIZE_BYTES,
    private val retryMaxAttempts: Int = RETRY_MAX_ATTEMPTS,
    private val retryDelayMs: Long = RETRY_DELAY_MS
) {

    private class SessionState(
        val files: DbxUserFilesRequests,
        val sessionId: String,
        val declaredTotalBytes: Long,
        val progressCallback: ((TransferProgress) -> Unit)?
    ) {
        var offset: Long = 0L

        fun reportProgress(bytesTransferred: Long) {
            progressCallback?.invoke(
                TransferProgress(bytesTransferred, totalBytesFor(declaredTotalBytes, bytesTransferred))
            )
        }

        fun progressListener(chunkStartOffset: Long): IOUtil.ProgressListener? {
            val callback = progressCallback ?: return null
            return IOUtil.ProgressListener { chunkWritten ->
                val transferred = chunkStartOffset + chunkWritten
                callback(TransferProgress(transferred, totalBytesFor(declaredTotalBytes, transferred)))
            }
        }
    }

    suspend fun upload(
        files: DbxUserFilesRequests,
        request: DropboxUploadRequest,
        inputStream: InputStream
    ): FileMetadata {
        if (request.fileSize in 1L..simpleUploadMaxBytes) {
            return uploadSingleStream(files, request, inputStream, request.fileSize)
        }
        val buffer = ByteArray(chunkSizeBytes)
        val firstRead = readChunk(inputStream, buffer)
        return if (request.fileSize <= 0L && firstRead < chunkSizeBytes) {
            uploadSingleStream(
                files = files,
                request = request,
                inputStream = ByteArrayInputStream(buffer, 0, firstRead),
                knownTotalBytes = firstRead.toLong()
            )
        } else {
            uploadViaSession(files, request, inputStream, buffer, firstRead)
        }
    }

    private fun uploadSingleStream(
        files: DbxUserFilesRequests,
        request: DropboxUploadRequest,
        inputStream: InputStream,
        knownTotalBytes: Long
    ): FileMetadata {
        // No retry on single-stream upload: a failed attempt has already consumed the caller's stream.
        val builder = files.uploadBuilder(request.filePath)
            .withMode(request.writeMode)
            .withAutorename(false)
        val callback = request.progressCallback
        return if (callback != null) {
            builder.uploadAndFinish(
                inputStream,
                IOUtil.ProgressListener { bytesWritten ->
                    callback(TransferProgress(bytesWritten, totalBytesFor(knownTotalBytes, bytesWritten)))
                }
            )
        } else {
            builder.uploadAndFinish(inputStream)
        }
    }

    private suspend fun uploadViaSession(
        files: DbxUserFilesRequests,
        request: DropboxUploadRequest,
        inputStream: InputStream,
        buffer: ByteArray,
        firstChunkLength: Int
    ): FileMetadata {
        val sessionId = startSessionChunk(files, request, buffer, firstChunkLength)
        val session = SessionState(files, sessionId, request.fileSize, request.progressCallback)
        session.offset = firstChunkLength.toLong()
        session.reportProgress(session.offset)

        val commitInfo = CommitInfo.newBuilder(request.filePath)
            .withMode(request.writeMode)
            .withAutorename(false)
            .build()

        if (firstChunkLength < chunkSizeBytes) {
            return finishSessionChunk(session, commitInfo, EMPTY_BYTES, 0)
        }

        var readLen = readChunk(inputStream, buffer)
        while (readLen == chunkSizeBytes) {
            appendSessionChunk(session, buffer, readLen)
            session.offset += readLen
            session.reportProgress(session.offset)
            readLen = readChunk(inputStream, buffer)
        }

        val metadata = finishSessionChunk(session, commitInfo, buffer, readLen)
        session.offset += readLen
        session.reportProgress(session.offset)
        return metadata
    }

    private suspend fun startSessionChunk(
        files: DbxUserFilesRequests,
        request: DropboxUploadRequest,
        buffer: ByteArray,
        length: Int
    ): String {
        val callback = request.progressCallback
        val listener = if (callback != null) {
            IOUtil.ProgressListener { chunkWritten ->
                callback(TransferProgress(chunkWritten, totalBytesFor(request.fileSize, chunkWritten)))
            }
        } else {
            null
        }
        return withChunkRetry("uploadSessionStart") {
            val stream = ByteArrayInputStream(buffer, 0, length)
            executeUploader(files.uploadSessionStart(), stream, listener).sessionId
        }
    }

    private suspend fun appendSessionChunk(
        session: SessionState,
        buffer: ByteArray,
        length: Int
    ) {
        val chunkOffset = session.offset
        withChunkRetry("uploadSessionAppend") {
            val cursor = UploadSessionCursor(session.sessionId, chunkOffset)
            val stream = ByteArrayInputStream(buffer, 0, length)
            val listener = session.progressListener(chunkOffset)
            try {
                executeUploader(session.files.uploadSessionAppendV2(cursor), stream, listener)
            } catch (e: UploadSessionAppendErrorException) {
                val correct = if (e.errorValue?.isIncorrectOffset == true) {
                    e.errorValue.incorrectOffsetValue.correctOffset
                } else {
                    NO_OFFSET
                }
                if (correct == chunkOffset + length) {
                    Timber.d("Dropbox upload session chunk already committed at offset $correct")
                } else {
                    throw e
                }
            }
        }
    }

    private suspend fun finishSessionChunk(
        session: SessionState,
        commitInfo: CommitInfo,
        buffer: ByteArray,
        length: Int
    ): FileMetadata {
        var currentOffset = session.offset
        var currentLength = length
        return withChunkRetry("uploadSessionFinish") {
            val cursor = UploadSessionCursor(session.sessionId, currentOffset)
            val stream = ByteArrayInputStream(buffer, 0, currentLength)
            val listener = session.progressListener(currentOffset)
            try {
                executeUploader(session.files.uploadSessionFinish(cursor, commitInfo), stream, listener)
            } catch (e: UploadSessionFinishErrorException) {
                val lookup = if (e.errorValue?.isLookupFailed == true) {
                    e.errorValue.lookupFailedValue
                } else {
                    null
                }
                val expectedEnd = currentOffset + currentLength
                val alreadyAppended = currentLength > 0 &&
                    lookup?.isIncorrectOffset == true &&
                    lookup.incorrectOffsetValue.correctOffset == expectedEnd
                if (alreadyAppended) {
                    Timber.d("Dropbox upload session finish retrying commit at offset $expectedEnd")
                    currentOffset = expectedEnd
                    currentLength = 0
                    val commitCursor = UploadSessionCursor(session.sessionId, expectedEnd)
                    executeUploader(
                        session.files.uploadSessionFinish(commitCursor, commitInfo),
                        ByteArrayInputStream(EMPTY_BYTES),
                        null
                    )
                } else {
                    throw e
                }
            }
        }
    }

    private suspend fun <T> withChunkRetry(operation: String, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        return DropboxClientUtils.withRetry(operation, retryMaxAttempts, retryDelayMs, block)
    }

    private suspend fun readChunk(inputStream: InputStream, buffer: ByteArray): Int {
        var filled = 0
        while (filled < buffer.size) {
            currentCoroutineContext().ensureActive()
            val read = inputStream.read(buffer, filled, buffer.size - filled)
            if (read < 0) break
            filled += read
        }
        return filled
    }

    private fun <R> executeUploader(
        uploader: DbxUploader<R, *, *>,
        stream: InputStream,
        listener: IOUtil.ProgressListener?
    ): R = if (listener != null) {
        uploader.uploadAndFinish(stream, listener)
    } else {
        uploader.uploadAndFinish(stream)
    }

    companion object {
        // Dropbox /2/files/upload rejects bodies above 150 MiB (CLOUD-SOURCES 0.1 rule 4).
        const val SIMPLE_UPLOAD_MAX_BYTES: Long = 150L * 1024L * 1024L

        // 4 MiB slices sit in CLOUD-SOURCES 0.1 rule 4's 4-8 MiB window, stay aligned with
        // Dropbox's 4 MiB session block unit, and keep peak heap bounded on legacy API 23 devices.
        const val CHUNK_SIZE_BYTES: Int = 4 * 1024 * 1024

        private const val RETRY_MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 2000L
        private const val NO_OFFSET = -1L
        private val EMPTY_BYTES = ByteArray(0)

        private fun totalBytesFor(declaredTotalBytes: Long, transferredBytes: Long): Long =
            if (declaredTotalBytes > 0L) declaredTotalBytes else transferredBytes
    }
}
