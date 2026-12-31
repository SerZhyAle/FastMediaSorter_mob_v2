package com.sza.fastmediasorter.data.transfer.strategies

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.NetworkCredentialsResolver
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.transfer.TransferStrategy
import com.sza.fastmediasorter.domain.transfer.DateNotPreservedReason
import com.sza.fastmediasorter.domain.transfer.TransferDateCaveatCollector
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

@Singleton
class LocalToSftpStrategy @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val sftpClient: SftpClient,
    private val credentialsResolver: NetworkCredentialsResolver
) : TransferStrategy {

    override suspend fun copy(
        source: Uri,
        destination: Uri,
        overwrite: Boolean,
        sourceCredentialsId: String?,
        progressCallback: ByteProgressCallback?
    ): Boolean = withContext(Dispatchers.IO) {
        // Always dispatch to IO - SftpClient does not switch dispatchers internally.
        // Resolve destination credentials
        val destCredentials = credentialsResolver.getCredentials(destination.toString())
        if (destCredentials == null) {
            Timber.e("LocalToSftpStrategy.copy: No credentials for destination $destination")
            return@withContext false
        }

        val destRemotePath = extractRemotePath(destination, destCredentials.server, destCredentials.port)

        // Get source input stream, file size, and modified time
        val (inputStream, fileSize, lastModifiedMs) = try {
            when (source.scheme) {
                "file", null -> {
                    val sourceFile = java.io.File(source.path ?: source.toString())
                    if (!sourceFile.exists()) {
                        Timber.e("LocalToSftpStrategy.copy: Source file does not exist")
                        return@withContext false
                    }
                    Triple(sourceFile.inputStream(), sourceFile.length(), sourceFile.lastModified())
                }
                "content" -> {
                    val stream = context.contentResolver.openInputStream(source)
                        ?: throw IllegalStateException("Cannot open content:// for reading")
                    val (size, modifiedMs) = contentMetadata(source)
                    Triple(stream, size, modifiedMs)
                }
                else -> {
                    Timber.e("LocalToSftpStrategy.copy: Unsupported source scheme ${source.scheme}")
                    return@withContext false
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "LocalToSftpStrategy.copy: Failed to open source")
            return@withContext false
        }

        // Upload to SFTP
        val connectionInfo = SftpClient.SftpConnectionInfo(
            host = destCredentials.server,
            port = destCredentials.port,
            username = destCredentials.username,
            password = destCredentials.password,
            privateKey = destCredentials.privateKey
        )
        val dateCaveats = coroutineContext[TransferDateCaveatCollector]

        return@withContext try {
            inputStream.use { input ->
                (overwrite || isRemoteNameFree(connectionInfo, destRemotePath)) &&
                    sftpClient.uploadFile(
                        connectionInfo = connectionInfo,
                        remotePath = destRemotePath,
                        inputStream = input,
                        fileSize = fileSize,
                        progressCallback = progressCallback,
                        modifiedTimeMs = lastModifiedMs.takeIf { it > 0L },
                        onDateNotPreserved = {
                            dateCaveats?.record(DateNotPreservedReason.REMOTE_SERVER_IGNORED)
                        }
                    ).isSuccess
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalToSftpStrategy.copy: Upload failed")
            false
        }
    }

    /**
     * A query that fails refuses the write: an unknown name is not a free one.
     * The check precedes the write without locking it - the client offers no exclusive create.
     */
    private suspend fun isRemoteNameFree(
        connectionInfo: SftpClient.SftpConnectionInfo,
        remotePath: String
    ): Boolean = sftpClient.exists(connectionInfo, remotePath).fold(
        onSuccess = { exists ->
            if (exists) Timber.w("LocalToSftpStrategy.copy: Destination already exists: $remotePath")
            !exists
        },
        onFailure = { error ->
            Timber.e(error, "LocalToSftpStrategy.copy: Cannot check destination, upload refused: $remotePath")
            false
        }
    )

    private fun contentMetadata(source: Uri): Pair<Long, Long> = try {
        context.contentResolver.query(source, null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use 0L to 0L
            val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
            val docModIndex = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val mediaModIndex = cursor.getColumnIndex(android.provider.MediaStore.MediaColumns.DATE_MODIFIED)
            val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else 0L
            val modifiedMs = when {
                docModIndex >= 0 && !cursor.isNull(docModIndex) -> cursor.getLong(docModIndex)
                mediaModIndex >= 0 && !cursor.isNull(mediaModIndex) ->
                    cursor.getLong(mediaModIndex) * MILLIS_PER_SECOND
                else -> 0L
            }
            size to modifiedMs
        } ?: (0L to 0L)
    } catch (_: Exception) {
        0L to 0L
    }

    /**
     * Extract remote path from SFTP URI
     * Example: sftp://server:22/path/to/file.txt -> /path/to/file.txt
     */
    private fun extractRemotePath(uri: Uri, host: String, port: Int): String {
        val full = uri.toString()
        val prefix = "sftp://$host:$port"
        return full.removePrefix(prefix).ifBlank { "/" }
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}
