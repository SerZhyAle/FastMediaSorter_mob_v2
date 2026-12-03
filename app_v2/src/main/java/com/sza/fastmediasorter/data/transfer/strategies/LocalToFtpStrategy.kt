package com.sza.fastmediasorter.data.transfer.strategies

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.data.cloud.NetworkCredentialsResolver
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import com.sza.fastmediasorter.data.transfer.TransferStrategy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalToFtpStrategy @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val ftpClient: FtpClient,
    private val credentialsResolver: NetworkCredentialsResolver
) : TransferStrategy {

    override suspend fun copy(
        source: Uri,
        destination: Uri,
        overwrite: Boolean,
        sourceCredentialsId: String?,
        progressCallback: ByteProgressCallback?
    ): Boolean = withContext(Dispatchers.IO) {
        // Always dispatch to IO - FtpClient does not switch dispatchers internally.
        // Resolve destination credentials
        val destCredentials = credentialsResolver.getCredentials(destination.toString())
        if (destCredentials == null) {
            Timber.e("LocalToFtpStrategy.copy: No credentials for destination $destination")
            return@withContext false
        }
        
        val destRemotePath = extractRemotePath(destination, destCredentials.server, destCredentials.port)
        
        // Get source input stream and file size
        val (inputStream, fileSize) = try {
            when (source.scheme) {
                "file", null -> {
                    val sourceFile = java.io.File(source.path ?: source.toString())
                    if (!sourceFile.exists()) {
                        Timber.e("LocalToFtpStrategy.copy: Source file does not exist")
                        return@withContext false
                    }
                    sourceFile.inputStream() to sourceFile.length()
                }
                "content" -> {
                    val stream = context.contentResolver.openInputStream(source)
                        ?: throw IllegalStateException("Cannot open content:// for reading")
                    val size = try {
                        context.contentResolver.query(source, null, null, null, null)?.use { cursor ->
                            val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                            if (cursor.moveToFirst() && sizeIndex >= 0) {
                                cursor.getLong(sizeIndex)
                            } else 0L
                        } ?: 0L
                    } catch (e: Exception) {
                        0L
                    }
                    stream to size
                }
                else -> {
                    Timber.e("LocalToFtpStrategy.copy: Unsupported source scheme ${source.scheme}")
                    return@withContext false
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "LocalToFtpStrategy.copy: Failed to open source")
            return@withContext false
        }
        
        return@withContext inputStream.use { input ->
            // Connect to FTP
            val connectResult = ftpClient.connect(
                host = destCredentials.server,
                port = destCredentials.port,
                username = destCredentials.username,
                password = destCredentials.password
            )

            if (connectResult.isFailure) {
                Timber.e("LocalToFtpStrategy.copy: Connection failed")
                return@use false
            }

            try {
                (overwrite || isRemoteNameFree(destRemotePath)) &&
                    ftpClient.uploadFile(
                        remotePath = destRemotePath,
                        inputStream = input,
                        fileSize = fileSize,
                        progressCallback = progressCallback
                    ).isSuccess
            } finally {
                ftpClient.disconnect()
            }
        }
    }

    /**
     * A listing that fails refuses the write: an unknown name is not a free one. The parent is listed
     * and matched exactly, so a server never reads brackets in the file name as a pattern.
     * The check precedes the write without locking it - FTP offers no exclusive create.
     */
    private suspend fun isRemoteNameFree(remotePath: String): Boolean {
        val parentPath = remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
        return ftpClient.listFiles(parentPath).fold(
            onSuccess = { names ->
                val isFree = remotePath.substringAfterLast('/') !in names
                if (!isFree) Timber.w("LocalToFtpStrategy.copy: Destination already exists: $remotePath")
                isFree
            },
            onFailure = { error ->
                Timber.e(error, "LocalToFtpStrategy.copy: Cannot check destination, upload refused: $remotePath")
                false
            }
        )
    }

    /**
     * Extract remote path from FTP URI
     * Example: ftp://server:21/path/to/file.txt -> /path/to/file.txt
     */
    private fun extractRemotePath(uri: Uri, host: String, port: Int): String {
        val full = uri.toString()
        val prefix = "ftp://$host:$port"
        return full.removePrefix(prefix).ifBlank { "/" }
    }
}
