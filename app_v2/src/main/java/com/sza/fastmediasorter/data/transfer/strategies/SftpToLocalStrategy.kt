package com.sza.fastmediasorter.data.transfer.strategies

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.storage.SyncedFileOutputStream
import com.sza.fastmediasorter.core.storage.openSyncedOutputStream
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.NetworkCredentialsResolver
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.transfer.TransferStrategy
import com.sza.fastmediasorter.domain.transfer.DateNotPreservedReason
import com.sza.fastmediasorter.domain.transfer.TransferDateCaveatCollector
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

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
        
        var destFile: java.io.File? = null
        val outputStream = try {
            when (destination.scheme) {
                "file", null -> {
                    val file = java.io.File(destination.path ?: destination.toString())
                    file.parentFile?.mkdirs()
                    destFile = file
                    SyncedFileOutputStream(file)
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
        val remoteAttrs = sftpClient.stat(connectionInfo, sourceRemotePath).getOrNull()
        val remoteSize = remoteAttrs?.size ?: 0L
        val remoteModifiedMs = remoteAttrs?.modifiedDate?.takeIf { it > 0L }
        val dateCaveats = coroutineContext[TransferDateCaveatCollector]

        return try {
            val succeeded = outputStream.use { output ->
                val downloadResult = sftpClient.downloadFile(
                    connectionInfo = connectionInfo,
                    remotePath = sourceRemotePath,
                    outputStream = output,
                    fileSize = remoteSize,
                    progressCallback = progressCallback
                )
                downloadResult.isSuccess
            }
            if (succeeded && remoteModifiedMs != null) {
                val target = destFile
                if (target != null) {
                    val kept = runCatching { target.setLastModified(remoteModifiedMs) }.getOrDefault(false) &&
                        abs(target.lastModified() - remoteModifiedMs) <= DATE_TOLERANCE_MS
                    if (!kept) {
                        Timber.w("SftpToLocalStrategy: storage did not keep modified time for %s", target.absolutePath)
                        dateCaveats?.record(DateNotPreservedReason.LOCAL_STORAGE_FORBADE)
                    }
                } else {
                    dateCaveats?.record(DateNotPreservedReason.LOCAL_STORAGE_FORBADE)
                }
            }
            succeeded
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

    private companion object {
        const val DATE_TOLERANCE_MS = 2_000L
    }
}
