package com.sza.fastmediasorter.data.cloud.datasource

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudLocations
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.CloudStorageClient
import kotlinx.coroutines.runBlocking
import timber.log.Timber
import java.io.IOException
import java.io.InputStream

/**
 * Finds the already-signed-in client for a provider label and an account (null: the account-less
 * default). It never restores a session: ExoPlayer calls it on its own thread, so the account has to be
 * acquired on a coroutine before the stream starts (FMSAND-5674).
 */
fun interface CloudClientResolver {
    fun resolve(provider: String, accountKey: String?): CloudStorageClient?
}

/** The player-side resolver over the account registry; the default client answers account-less locations. */
fun CloudAccountClients.asResolver(): CloudClientResolver = CloudClientResolver { provider, accountKey ->
    val cloudProvider = when (provider) {
        "googledrive", "google_drive" -> CloudProvider.GOOGLE_DRIVE
        "onedrive" -> CloudProvider.ONEDRIVE
        "dropbox" -> CloudProvider.DROPBOX
        else -> null
    }
    cloudProvider?.let { peek(it, accountKey) ?: defaultClient(it).takeIf { accountKey.isNullOrBlank() } }
}

/**
 * ExoPlayer DataSource for streaming media from the cloud provider named by the URI authority.
 * Supports range requests for seeking in video/audio files.
 */
class CloudDataSource(
    private val clients: CloudClientResolver
) : BaseDataSource(/* isNetwork = */ true) {

    private var inputStream: InputStream? = null
    private var bytesRemaining: Long = 0
    private var opened = false
    private var currentFileId: String? = null
    private var currentProvider: String? = null
    private var currentAccountKey: String? = null

    override fun open(dataSpec: DataSpec): Long {
        Timber.d("CloudDataSource.open: uri=${dataSpec.uri}")
        
        try {
            // Notify listeners that transfer is initializing
            transferInitializing(dataSpec)
            
            // Extract provider and fileId from cloud:// URI
            // Format: cloud://{provider}/{fileId}
            val provider = extractProvider(dataSpec.uri)
            val fileId = extractFileId(dataSpec.uri)
            
            currentProvider = provider
            currentFileId = fileId
            currentAccountKey = extractAccountKey(dataSpec.uri)

            Timber.d("CloudDataSource.open: Provider=$provider, FileId=$fileId")

            val client = clients.resolve(provider, currentAccountKey) ?: run {
                Timber.e("CloudDataSource.open: Unsupported cloud provider: $provider")
                throw IOException("Unsupported cloud provider: $provider")
            }
            
            // Get authenticated download stream from specific client
            val result = runBlocking {
                client.getFileInputStream(fileId, dataSpec.position, dataSpec.length)
            }
            
            when (result) {
                is CloudResult.Success -> {
                    inputStream = result.data
                    
                    // Calculate bytes remaining
                    bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                        dataSpec.length
                    } else {
                        // Unknown length - will read until end
                        C.LENGTH_UNSET.toLong()
                    }
                    
                    opened = true
                    
                    // Notify listeners that transfer started
                    transferStarted(dataSpec)
                    
                    Timber.d("CloudDataSource.open: Stream opened successfully, bytesRemaining=$bytesRemaining")
                    return bytesRemaining
                }
                is CloudResult.Error -> {
                    Timber.e("CloudDataSource.open: Failed to open stream - ${result.message}")
                    throw IOException("Failed to open cloud stream: ${result.message}")
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "CloudDataSource.open: Exception during open")
            throw IOException("Failed to open cloud data source", e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) {
            return 0
        }
        
        if (bytesRemaining == 0L) {
            return C.RESULT_END_OF_INPUT
        }
        
        return try {
            val stream = inputStream ?: throw IOException("Input stream is null")
            
            val bytesToRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                length
            } else {
                minOf(bytesRemaining, length.toLong()).toInt()
            }
            
            val bytesRead = stream.read(buffer, offset, bytesToRead)
            
            if (bytesRead == -1) {
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    Timber.w("CloudDataSource.read: Stream ended prematurely")
                }
                C.RESULT_END_OF_INPUT
            } else {
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining -= bytesRead
                }
                
                bytesTransferred(bytesRead)
                bytesRead
            }
        } catch (e: Exception) {
            Timber.e(e, "CloudDataSource.read: Exception during read")
            throw IOException("Failed to read from cloud stream", e)
        }
    }

    override fun getUri(): Uri? {
        return currentFileId?.let { fileId ->
            currentProvider?.let { provider ->
                Uri.parse("cloud://${CloudLocations.authorityOf(provider, currentAccountKey)}/$fileId")
            }
        }
    }

    override fun close() {
        Timber.d("CloudDataSource.close: Closing stream")
        
        try {
            inputStream?.close()
        } catch (e: Exception) {
            Timber.e(e, "CloudDataSource.close: Exception during close")
        } finally {
            inputStream = null
            bytesRemaining = 0
            if (opened) {
                opened = false
                transferEnded()
            }
            currentFileId = null
            currentProvider = null
            currentAccountKey = null
        }
    }

    private fun extractProvider(uri: Uri): String {
        // Format: cloud://{provider}[~{account}]/{fileId}
        // Authority part of URI corresponds to the provider (e.g., googledrive, onedrive, dropbox).
        // The raw authority is read because the decoded one would hide where the account suffix starts.
        val authority = uri.encodedAuthority ?: throw IOException("Invalid cloud URI: no authority (provider)")
        val provider = CloudLocations.splitAuthority(authority).first.lowercase()

        // Normalize names if necessary (though they should be consistent)
        return when (provider) {
            "googledrive", "google_drive" -> "googledrive"
            "onedrive", "dropbox" -> provider
            else -> {
                Timber.w("CloudDataSource: Unknown provider '$provider', assuming it matches client key")
                provider
            }
        }
    }

    /** The account the URI names, or null for an account-less location. */
    private fun extractAccountKey(uri: Uri): String? =
        uri.encodedAuthority?.let { CloudLocations.splitAuthority(it).second }

    private fun extractFileId(uri: Uri): String {
        // Format: cloud://{provider}[~{account}]/{fileId}
        val path = uri.path ?: throw IOException("Invalid cloud URI: no path")
        // Remove leading slash if present
        val fileId = if (path.startsWith("/")) path.substring(1) else path
        
        Timber.d("CloudDataSource.extractFileId: URI=$uri, extracted fileId='$fileId'")
        
        if (fileId.isEmpty()) {
            Timber.e("CloudDataSource.extractFileId: EMPTY fileId extracted from URI: $uri")
            throw IOException("Invalid cloud URI: no fileId in path")
        }
        
        return fileId
    }
}

/**
 * Factory for creating CloudDataSource instances.
 */
class CloudDataSourceFactory(
    private val clients: CloudClientResolver
) : DataSource.Factory {
    
    override fun createDataSource(): DataSource {
        return CloudDataSource(clients)
    }
}
