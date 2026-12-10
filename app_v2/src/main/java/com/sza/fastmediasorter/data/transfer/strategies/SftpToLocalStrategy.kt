package com.sza.fastmediasorter.data.transfer.strategies

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.NetworkCredentialsResolver
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.transfer.SyncedFileOutputStream
import com.sza.fastmediasorter.data.transfer.TransferStrategy
import com.sza.fastmediasorter.data.transfer.openSyncedOutputStream
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SftpToLocalStrategy @Inject constructor(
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
    ): Boolean {
        // Resolve source credentials
        val sourceCredentials = credentialsResolver.getCredentials(source.toString(), sourceCredentialsId)
        if (sourceCredentials == null) {
            Timber.e("SftpToLocalStrategy.copy: No credentials for source $source")
            return false
        }

        val sourceRemotePath = remotePathOf(source)
        
        val outputStream = try {
            when (destination.scheme) {
                "file", null -> {
                    val destFile = java.io.File(destination.path ?: destination.toString())
                    destFile.parentFile?.mkdirs()
                    SyncedFileOutputStream(destFile)
                }
                "content" -> {
                    // "wt": plain "w" leaves the tail of a longer previous document behind on some providers.
                    context.contentResolver.openSyncedOutputStream(destination, "wt")
                        ?: throw IllegalStateException("Cannot open content:// for writing")
                }
                else -> {
                    Timber.e("SftpToLocalStrategy.copy: Unsupported destination scheme ${destination.scheme}")
                    return false
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "SftpToLocalStrategy.copy: Failed to open destination")
            return false
        }
        
        // Download from SFTP
        val connectionInfo = SftpClient.SftpConnectionInfo(
            host = sourceCredentials.server,
            port = sourceCredentials.port,
            username = sourceCredentials.username,
            password = sourceCredentials.password,
            privateKey = sourceCredentials.privateKey
        )
        
        // SftpClient reports progress only for a known size.
        val remoteSize = sftpClient.stat(connectionInfo, sourceRemotePath).getOrNull()?.size ?: 0L

        return try {
            outputStream.use { output ->
                val downloadResult = sftpClient.downloadFile(
                    connectionInfo = connectionInfo,
                    remotePath = sourceRemotePath,
                    outputStream = output,
                    fileSize = remoteSize,
                    progressCallback = progressCallback
                )
                downloadResult.isSuccess
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "SftpToLocalStrategy.copy: Download failed")
            false
        }
    }
    
    /**
     * Remote path taken from the URI itself: a prefix built from the credential's host and port
     * misses when the resource was added by another host spelling or without a port.
     */
    private fun remotePathOf(uri: Uri): String =
        uri.toString().substringAfter("://").substringAfter('/', "").let { "/$it" }
}
