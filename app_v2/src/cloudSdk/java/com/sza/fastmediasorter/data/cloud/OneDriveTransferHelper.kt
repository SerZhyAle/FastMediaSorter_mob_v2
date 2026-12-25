package com.sza.fastmediasorter.data.cloud

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.HttpTimeouts
import com.sza.fastmediasorter.core.network.applyTimeouts
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Handles OneDrive chunked upload sessions (>= 4 MiB) and HTTP 202 async copy monitor polling
 * per CLOUD-SOURCES 0.1 rules 4 and 6: never sends Graph Authorization headers to pre-authenticated
 * uploadUrl or monitor hosts, and never logs uploadUrl or monitorUrl values.
 */
internal class OneDriveTransferHelper(
    private val context: Context,
    private val graphApiBase: String,
    private val makeAuthenticatedRequest: suspend (URL, String, String, String?) -> OneDriveRestClientUtils.ApiResponse
) {

    /** Single-request PUT of file content, for a new item or onto an existing one. */
    suspend fun putContent(
        url: URL,
        token: String,
        inputStream: InputStream,
        mimeType: String,
        fileSize: Long,
        progressCallback: ((TransferProgress) -> Unit)? = null
    ): CloudResult<CloudFile> {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.applyTimeouts(HttpTimeouts.uploadReadTimeoutMs(fileSize))
            connection.requestMethod = "PUT"
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", mimeType)
            connection.doOutput = true
            // S1361: see GoogleDriveMultipartUploader - a body with no declared length is buffered
            // whole in memory and drains after the response read has already started counting.
            if (fileSize > 0L) connection.setFixedLengthStreamingMode(fileSize)
            val outputStream = connection.outputStream
            copyStreamWithProgress(inputStream, outputStream, fileSize, progressCallback)
            outputStream.flush()

            val responseCode = connection.responseCode
            return when (responseCode) {
                in HttpURLConnection.HTTP_OK until HttpURLConnection.HTTP_MULT_CHOICE -> {
                    val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    val parentId = json.optJSONObject("parentReference")?.optString("id", "root") ?: "root"
                    CloudResult.Success(OneDriveRestClientUtils.parseItem(json, parentId))
                }
                HttpURLConnection.HTTP_CONFLICT ->
                    CloudResult.Error(context.getString(R.string.error_reason_already_exists))
                else -> {
                    val error = connection.errorStream?.bufferedReader()?.use { it.readText() } ?: "Unknown error"
                    Timber.e("Failed to upload file: HTTP $responseCode: $error")
                    CloudResult.Error(context.getString(R.string.cloud_upload_failed))
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    suspend fun uploadViaSession(
        token: String,
        parentFolderId: String?,
        fileName: String,
        fileSize: Long,
        inputStream: InputStream,
        overwrite: Boolean,
        progressCallback: ((TransferProgress) -> Unit)?
    ): CloudResult<CloudFile> {
        val uploadUrlResult = createUploadSessionUrl(token, parentFolderId, fileName, overwrite)
        val uploadUrl = when (uploadUrlResult) {
            is CloudResult.Success -> uploadUrlResult.data
            is CloudResult.Error -> return uploadUrlResult
        }
        var completed = false
        return try {
            val result = streamChunksToSession(uploadUrl, inputStream, fileSize, progressCallback)
            completed = result is CloudResult.Success
            result
        } finally {
            if (!completed) {
                withContext(NonCancellable) { deleteUploadSessionBestEffort(uploadUrl) }
            }
        }
    }

    private suspend fun createUploadSessionUrl(
        token: String,
        parentFolderId: String?,
        fileName: String,
        overwrite: Boolean
    ): CloudResult<String> {
        val encodedName = Uri.encode(fileName)
        val endpoint = parentFolderId
            ?.let { "$graphApiBase/me/drive/items/$it:/$encodedName:/createUploadSession" }
            ?: "$graphApiBase/me/drive/root:/$encodedName:/createUploadSession"
        val body = JSONObject().put(
            "item",
            JSONObject().put(
                "@microsoft.graph.conflictBehavior",
                OneDriveRestClientUtils.buildConflictBehavior(overwrite)
            )
        ).toString()

        val response = makeAuthenticatedRequest(URL(endpoint), "POST", token, body)
        return if (response.isSuccess && !response.data.isNullOrBlank()) {
            val url = JSONObject(response.data).optString("uploadUrl")
            if (url.isNotBlank()) {
                CloudResult.Success(url)
            } else {
                CloudResult.Error(context.getString(R.string.cloud_upload_failed))
            }
        } else if (response.httpCode == HttpURLConnection.HTTP_CONFLICT) {
            CloudResult.Error(context.getString(R.string.error_reason_already_exists))
        } else {
            CloudResult.Error(context.getString(R.string.cloud_upload_failed))
        }
    }

    private suspend fun streamChunksToSession(
        uploadUrl: String,
        inputStream: InputStream,
        fileSize: Long,
        progressCallback: ((TransferProgress) -> Unit)?
    ): CloudResult<CloudFile> {
        val chunkSize = minOf(OneDriveRestClientUtils.UPLOAD_SESSION_CHUNK_BYTES.toLong(), fileSize).toInt()
        val buffer = ByteArray(chunkSize.coerceAtLeast(1))
        var offset = 0L
        var finalResult: CloudResult<CloudFile>? = null

        while (offset < fileSize && finalResult == null) {
            currentCoroutineContext().ensureActive()
            val readLen = readExactChunk(inputStream, buffer)
            if (readLen <= 0) {
                finalResult = CloudResult.Error(context.getString(R.string.cloud_upload_failed))
            } else {
                when (val outcome = uploadChunkWithRetry(uploadUrl, buffer, readLen, offset, fileSize)) {
                    is ChunkOutcome.Continue -> {
                        offset += readLen
                        progressCallback?.invoke(TransferProgress(offset, fileSize))
                    }
                    is ChunkOutcome.Finished -> {
                        offset += readLen
                        progressCallback?.invoke(TransferProgress(offset, fileSize))
                        finalResult = CloudResult.Success(outcome.file)
                    }
                    is ChunkOutcome.Failed -> finalResult = outcome.error
                }
            }
        }
        return finalResult ?: CloudResult.Error(context.getString(R.string.cloud_upload_failed))
    }

    private fun readExactChunk(inputStream: InputStream, buffer: ByteArray): Int {
        var filled = 0
        while (filled < buffer.size) {
            val read = inputStream.read(buffer, filled, buffer.size - filled)
            if (read < 0) break
            filled += read
        }
        return filled
    }

    private suspend fun uploadChunkWithRetry(
        uploadUrl: String,
        buffer: ByteArray,
        length: Int,
        offset: Long,
        totalSize: Long
    ): ChunkOutcome {
        var outcome: ChunkOutcome? = null
        var attempt = 0
        while (attempt < MAX_CHUNK_RETRIES && outcome == null) {
            currentCoroutineContext().ensureActive()
            val response = putChunkOnce(uploadUrl, buffer, length, offset, totalSize)
            if (response is ChunkPutResult.Retryable && attempt < MAX_CHUNK_RETRIES - 1) {
                delay(response.delayMs)
                attempt++
            } else {
                outcome = mapChunkPutResult(response)
            }
        }
        return outcome ?: ChunkOutcome.Failed(CloudResult.Error(context.getString(R.string.cloud_upload_failed)))
    }

    private fun putChunkOnce(
        uploadUrl: String,
        buffer: ByteArray,
        length: Int,
        offset: Long,
        totalSize: Long
    ): ChunkPutResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(uploadUrl).openConnection() as HttpURLConnection
            connection.applyTimeouts(HttpTimeouts.uploadReadTimeoutMs(length.toLong()))
            connection.requestMethod = "PUT"
            // Never send Graph Authorization header to pre-authenticated uploadUrl hosts.
            connection.setRequestProperty("Content-Length", length.toString())
            connection.setRequestProperty("Content-Range", "bytes $offset-${offset + length - 1}/$totalSize")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(length)
            connection.outputStream.use { it.write(buffer, 0, length) }
            classifyChunkResponse(connection)
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            Timber.w("OneDrive chunk PUT transport error at offset $offset: ${e.javaClass.simpleName}")
            ChunkPutResult.Retryable(DEFAULT_RETRY_DELAY_MS, e)
        } finally {
            connection?.disconnect()
        }
    }

    private fun classifyChunkResponse(connection: HttpURLConnection): ChunkPutResult {
        val code = connection.responseCode
        val retryAfter = connection.getHeaderField("Retry-After")
        return when {
            code == HttpURLConnection.HTTP_ACCEPTED -> ChunkPutResult.Accepted
            code in HTTP_OK_MIN..HTTP_OK_MAX -> {
                val body = connection.inputStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val json = JSONObject(body)
                val parentId = json.optJSONObject("parentReference")?.optString("id", "root") ?: "root"
                ChunkPutResult.Created(OneDriveRestClientUtils.parseItem(json, parentId))
            }
            code == HttpURLConnection.HTTP_CONFLICT -> ChunkPutResult.Conflict
            code == HTTP_TOO_MANY_REQUESTS || code in HTTP_SERVER_ERROR_MIN..HTTP_SERVER_ERROR_MAX -> {
                val delayMs = OneDriveRestClientUtils.parseRetryAfterMs(
                    retryAfter,
                    DEFAULT_RETRY_DELAY_MS,
                    MAX_RETRY_DELAY_MS
                )
                ChunkPutResult.Retryable(delayMs, IOException("HTTP $code"))
            }
            else -> ChunkPutResult.TerminalError(code)
        }
    }

    private fun mapChunkPutResult(result: ChunkPutResult): ChunkOutcome = when (result) {
        ChunkPutResult.Accepted -> ChunkOutcome.Continue
        is ChunkPutResult.Created -> ChunkOutcome.Finished(result.file)
        ChunkPutResult.Conflict ->
            ChunkOutcome.Failed(CloudResult.Error(context.getString(R.string.error_reason_already_exists)))
        is ChunkPutResult.Retryable ->
            ChunkOutcome.Failed(CloudResult.Error(context.getString(R.string.cloud_upload_failed), result.cause))
        is ChunkPutResult.TerminalError ->
            ChunkOutcome.Failed(CloudResult.Error(context.getString(R.string.cloud_upload_failed)))
    }

    private fun deleteUploadSessionBestEffort(uploadUrl: String) {
        var connection: HttpURLConnection? = null
        try {
            connection = URL(uploadUrl).openConnection() as HttpURLConnection
            connection.applyTimeouts()
            connection.requestMethod = "DELETE"
            connection.responseCode
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            Timber.w("OneDrive upload session cleanup skipped: ${e.javaClass.simpleName}")
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun pollCopyMonitor(
        monitorUrl: String,
        newParentId: String,
        fallbackName: String,
        fetchMetadata: suspend (String) -> CloudResult<CloudFile>
    ): CloudResult<CloudFile> {
        var result: CloudResult<CloudFile>? = null
        var attempt = 0
        var backoffMs = COPY_POLL_INITIAL_MS

        while (attempt < MAX_COPY_POLL_ATTEMPTS && result == null) {
            currentCoroutineContext().ensureActive()
            val poll = fetchMonitorOnce(monitorUrl, backoffMs)
            when (poll) {
                is MonitorPollResult.Completed ->
                    result = resolveCopiedFile(poll.resourceId, newParentId, fallbackName, fetchMetadata)
                is MonitorPollResult.Failed ->
                    result = CloudResult.Error(context.getString(R.string.error_copy_failed))
                is MonitorPollResult.Pending -> {
                    delay(poll.delayMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_POLL_DELAY_MS)
                    attempt++
                }
            }
        }
        return result ?: CloudResult.Error(context.getString(R.string.error_copy_failed))
    }

    private suspend fun resolveCopiedFile(
        resourceId: String?,
        newParentId: String,
        fallbackName: String,
        fetchMetadata: suspend (String) -> CloudResult<CloudFile>
    ): CloudResult<CloudFile> {
        if (!resourceId.isNullOrBlank()) {
            val metadata = fetchMetadata(resourceId)
            if (metadata is CloudResult.Success) return metadata
        }
        return CloudResult.Success(
            CloudFile(
                id = resourceId.orEmpty(),
                name = fallbackName,
                path = newParentId,
                isFolder = false,
                size = 0L,
                modifiedDate = System.currentTimeMillis()
            )
        )
    }

    private fun fetchMonitorOnce(monitorUrl: String, defaultDelayMs: Long): MonitorPollResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(monitorUrl).openConnection() as HttpURLConnection
            connection.applyTimeouts()
            connection.requestMethod = "GET"
            // Never log monitorUrl and never send Graph Authorization header to monitor URL.
            val code = connection.responseCode
            val retryAfter = connection.getHeaderField("Retry-After")
            val delayMs = OneDriveRestClientUtils.parseRetryAfterMs(retryAfter, defaultDelayMs, MAX_POLL_DELAY_MS)
            when {
                code in HTTP_OK_MIN..HTTP_OK_MAX -> {
                    val body = connection.inputStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    when (val state = OneDriveRestClientUtils.parseCopyMonitorStatus(body)) {
                        is OneDriveRestClientUtils.CopyMonitorState.Completed ->
                            MonitorPollResult.Completed(state.resourceId)
                        is OneDriveRestClientUtils.CopyMonitorState.Failed -> MonitorPollResult.Failed
                        OneDriveRestClientUtils.CopyMonitorState.InProgress -> MonitorPollResult.Pending(delayMs)
                    }
                }
                code == HTTP_TOO_MANY_REQUESTS || code in HTTP_SERVER_ERROR_MIN..HTTP_SERVER_ERROR_MAX ->
                    MonitorPollResult.Pending(delayMs)
                else -> MonitorPollResult.Failed
            }
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            MonitorPollResult.Pending(defaultDelayMs)
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun downloadFromUrl(
        downloadUrl: String,
        outputStream: java.io.OutputStream,
        size: Long,
        progressCallback: ((TransferProgress) -> Unit)?
    ): CloudResult<Boolean> {
        val connection = URL(downloadUrl).openConnection() as HttpURLConnection
        connection.applyTimeouts(HttpTimeouts.STREAM_READ_MS)
        connection.requestMethod = "GET"
        return try {
            val inputStream = java.io.BufferedInputStream(connection.inputStream)
            copyStreamWithProgress(inputStream, outputStream, size, progressCallback)
            outputStream.flush()
            CloudResult.Success(true)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun downloadThumbnail(
        token: String,
        fileId: String,
        size: Int,
        failedMessage: String
    ): CloudResult<InputStream> {
        val thumbnailSize = when {
            size <= THUMBNAIL_SMALL_MAX_PX -> "small"
            size <= THUMBNAIL_MEDIUM_MAX_PX -> "medium"
            else -> "large"
        }
        val normalizedId = OneDriveRestClientUtils.normalizeCloudItemReference(fileId)
        val url = URL("$graphApiBase/me/drive/items/$normalizedId/thumbnails/0/$thumbnailSize/content")
        val connection = url.openConnection() as HttpURLConnection
        connection.applyTimeouts()
        connection.requestMethod = "GET"
        connection.setRequestProperty("Authorization", "Bearer $token")
        return try {
            val responseCode = connection.responseCode
            if (responseCode in HTTP_OK_MIN..HTTP_OK_MAX) {
                CloudResult.Success(connection.inputStream.readBytes().inputStream())
            } else {
                Timber.e("Failed to get thumbnail: HTTP $responseCode")
                CloudResult.Error(failedMessage)
            }
        } finally {
            connection.disconnect()
        }
    }

    suspend fun copyStreamWithProgress(
        input: InputStream,
        output: java.io.OutputStream,
        totalSize: Long,
        progressCallback: ((TransferProgress) -> Unit)?
    ): Long {
        val buffer = ByteArray(TRANSFER_BUFFER_BYTES)
        var totalBytes = 0L
        var bytesRead = input.read(buffer)
        while (bytesRead != -1) {
            currentCoroutineContext().ensureActive()
            output.write(buffer, 0, bytesRead)
            totalBytes += bytesRead
            progressCallback?.invoke(TransferProgress(totalBytes, totalSize))
            bytesRead = input.read(buffer)
        }
        return totalBytes
    }

    private sealed interface ChunkPutResult {
        data object Accepted : ChunkPutResult
        data class Created(val file: CloudFile) : ChunkPutResult
        data object Conflict : ChunkPutResult
        data class Retryable(val delayMs: Long, val cause: Throwable) : ChunkPutResult
        data class TerminalError(val httpCode: Int) : ChunkPutResult
    }

    private sealed interface ChunkOutcome {
        data object Continue : ChunkOutcome
        data class Finished(val file: CloudFile) : ChunkOutcome
        data class Failed(val error: CloudResult.Error) : ChunkOutcome
    }

    private sealed interface MonitorPollResult {
        data class Completed(val resourceId: String?) : MonitorPollResult
        data class Pending(val delayMs: Long) : MonitorPollResult
        data object Failed : MonitorPollResult
    }

    private companion object {
        const val MAX_CHUNK_RETRIES = 3
        const val MAX_COPY_POLL_ATTEMPTS = 60
        const val DEFAULT_RETRY_DELAY_MS = 2_000L
        const val MAX_RETRY_DELAY_MS = 30_000L
        const val COPY_POLL_INITIAL_MS = 1_000L
        const val MAX_POLL_DELAY_MS = 10_000L
        const val HTTP_OK_MIN = 200
        const val HTTP_OK_MAX = 299
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val HTTP_SERVER_ERROR_MIN = 500
        const val HTTP_SERVER_ERROR_MAX = 599
        const val TRANSFER_BUFFER_BYTES = 65_536
        const val THUMBNAIL_SMALL_MAX_PX = 96
        const val THUMBNAIL_MEDIUM_MAX_PX = 176
    }
}
