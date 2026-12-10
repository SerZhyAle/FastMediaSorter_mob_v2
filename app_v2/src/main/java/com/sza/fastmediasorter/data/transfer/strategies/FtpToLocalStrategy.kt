package com.sza.fastmediasorter.data.transfer.strategies

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.data.cloud.NetworkCredentialsResolver
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.data.transfer.SyncedFileOutputStream
import com.sza.fastmediasorter.data.transfer.TransferStrategy
import com.sza.fastmediasorter.data.transfer.openSyncedOutputStream
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FtpToLocalStrategy @Inject constructor(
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
    ): Boolean {
        // Resolve source credentials
        val sourceCredentials = credentialsResolver.getCredentials(source.toString(), sourceCredentialsId)
        if (sourceCredentials == null) {
            Timber.e("FtpToLocalStrategy.copy: No credentials for source $source")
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
                    Timber.e("FtpToLocalStrategy.copy: Unsupported destination scheme ${destination.scheme}")
                    return false
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "FtpToLocalStrategy.copy: Failed to open destination")
            return false
        }
        
        // Own connection: the singleton one is shared with browsing, and a long download on it
        // would collide with any FTP listing started meanwhile.
        val downloadResult = try {
            outputStream.use { output ->
                ftpClient.downloadFileWithNewConnection(
                    host = sourceCredentials.server,
                    port = sourceCredentials.port,
                    username = sourceCredentials.username,
                    password = sourceCredentials.password,
                    remotePath = sourceRemotePath,
                    outputStream = output,
                    fileSize = 0L,
                    progressCallback = progressCallback
                )
            }
        } catch (e: IOException) {
            // The destination syncs on close, so a full volume fails here after a clean download.
            Result.failure(e)
        }
        if (downloadResult.isFailure) {
            Timber.e(downloadResult.exceptionOrNull(), "FtpToLocalStrategy.copy: download failed for $source")
        }
        return downloadResult.isSuccess
    }

    /** Remote path from the URI itself, not from a prefix built out of the credential's host. */
    private fun remotePathOf(uri: Uri): String =
        uri.toString().substringAfter("://").substringAfter('/', "").let { "/$it" }
}
