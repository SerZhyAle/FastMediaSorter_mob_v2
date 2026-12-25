package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.data.network.model.SmbConnectionInfo
import com.sza.fastmediasorter.data.network.model.SmbResult
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.domain.streams.StreamAddressSchemes
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.ui.player.standalone.StandaloneFileOpHandlers
import com.sza.fastmediasorter.ui.player.standalone.StandaloneNetworkClients
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import kotlin.LazyThreadSafetyMode

/**
 * Manages network file downloads/uploads for PlayerActivity:
 * - Downloads network files (SMB/S/FTP/Cloud) to temp cache for reading (TEXT/PDF)
 * - Downloads network files for editing (with upload tracking)
 * - Uploads edited files back to network locations
 * - Supports SMB, SFTP, FTP, Google Drive, Dropbox, OneDrive
 */
class NetworkFileManager(
    private val context: Context,
    private val clients: StandaloneNetworkClients,
    private val handlers: StandaloneFileOpHandlers,
    private val callback: NetworkFileCallback
) {
    private val resolvedSmbClient by lazy(LazyThreadSafetyMode.NONE) { clients.smbClient.get() }
    private val resolvedSftpClient by lazy(LazyThreadSafetyMode.NONE) { clients.sftpClient.get() }
    private val resolvedFtpClient by lazy(LazyThreadSafetyMode.NONE) { clients.ftpClient.get() }
    private val resolvedCredentialsRepository by lazy(LazyThreadSafetyMode.NONE) { clients.credentialsRepository.get() }
    private val resolvedSmbFileOperationHandler by lazy(LazyThreadSafetyMode.NONE) {
        handlers.smbFileOperationHandler.get()
    }
    private val resolvedSftpFileOperationHandler by lazy(LazyThreadSafetyMode.NONE) {
        handlers.sftpFileOperationHandler.get()
    }
    private val resolvedFtpFileOperationHandler by lazy(LazyThreadSafetyMode.NONE) {
        handlers.ftpFileOperationHandler.get()
    }
    private val resolvedCloudFileOperationHandler by lazy(LazyThreadSafetyMode.NONE) {
        handlers.cloudFileOperationHandler.get()
    }
    private val resolvedUnifiedCache by lazy(LazyThreadSafetyMode.NONE) { handlers.unifiedCache.get() }

    
    interface NetworkFileCallback {
        fun getCurrentResource(): MediaResource?
        fun showError(message: String)
    }
    
    // Track temp file for network edits (uploaded on save)
    private var currentEditingFile: MediaFile? = null
    private var currentEditingTempFile: File? = null
    
    /**
     * Prepare file for reading. Returns File object (local or downloaded temp file).
     * Throws Exception if download fails.
     */
    suspend fun prepareFileForRead(mediaFile: MediaFile): File {
        // Local files and file:// URIs - return directly
        val localPath = resolveLocalPath(mediaFile.path)
        if (localPath != null) {
            val f = File(localPath)
            if (f.exists()) return f

            // Fallback 1: MediaStore contentUri - available for media files on API 29+.
            // Files in Android/data/<other_package>/ may not have one, but worth checking.
            val contentUri = mediaFile.contentUri
            if (!contentUri.isNullOrEmpty()) {
                Timber.w("NetworkFileManager: File.exists()=false, trying contentUri fallback: $contentUri")
                return copyUriToTemp(contentUri, mediaFile.name)
            }

            // Fallback 2: try direct FileInputStream - handles the Android FUSE quirk where
            // File.exists() returns false (e.g. stat() denied on parent) but the file itself
            // is still accessible. Also surfaces EACCES as IOException for better diagnostics.
            try {
                return copyFileToTemp(f, mediaFile.name)
            } catch (e: java.io.IOException) {
                Timber.w(e, "NetworkFileManager: direct stream fallback failed for $localPath")
                throw java.io.FileNotFoundException("Local file not found: $localPath")
            }
        }

        // Content URIs from external intents (e.g. "Open With") - copy to temp file
        if (mediaFile.path.startsWith("content://")) {
            return copyUriToTemp(mediaFile.path, mediaFile.name)
        }

        // Streaming URLs (http://, https://, rtsp://) - played directly, not downloaded as local files
        val mediaPath = mediaFile.path
        if (StreamAddressSchemes.isStream(mediaPath)) {
            Timber.w("NetworkFileManager: Skipping file download for stream URL: ${mediaFile.path}")
            throw IllegalArgumentException("Unsupported streaming protocol for local file operation: ${mediaFile.path}")
        }

        // Network files - download to temp cache
        return downloadNetworkFileForRead(mediaFile)
    }

    private suspend fun copyUriToTemp(uriString: String, fileName: String): File = withContext(Dispatchers.IO) {
        val uri = android.net.Uri.parse(uriString)
        val ext = fileName.substringAfterLast('.', "bin")
        val tempFile = File(context.cacheDir, "standalone_content_${System.currentTimeMillis()}.$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output -> input.copyTo(output) }
        } ?: throw java.io.IOException("Cannot open content URI: $uriString")
        Timber.d("NetworkFileManager: content URI copied to temp file: ${tempFile.path}")
        tempFile
    }

    private suspend fun copyFileToTemp(file: File, fileName: String): File = withContext(Dispatchers.IO) {
        val ext = fileName.substringAfterLast('.', "bin")
        val tempFile = File(context.cacheDir, "local_fallback_${System.currentTimeMillis()}.$ext")
        file.inputStream().use { input ->
            tempFile.outputStream().use { output -> input.copyTo(output) }
        }
        Timber.d("NetworkFileManager: local file copied to temp via InputStream (File.exists() was false): ${tempFile.path}")
        tempFile
    }

    private suspend fun copyContentUriToTemp(mediaFile: MediaFile): File =
        copyUriToTemp(mediaFile.path, mediaFile.name)
    
    /**
     * Prepare file for writing. Returns temp file for network files (will be uploaded after edit).
     * Returns null if resource is read-only.
     */
    suspend fun prepareFileForWrite(mediaFile: MediaFile): File? {
        val resource = callback.getCurrentResource()
        
        // S1019: shared write-policy resolver - matches the UI affordance so an offered edit is not
        // blocked here for a network resource the user marked writable.
        if (resource == null || !resource.allowsWriteOperations()) {
            Timber.w("prepareFileForWrite: Resource is read-only")
            withContext(Dispatchers.Main) {
                callback.showError(context.getString(R.string.error_reason_read_only))
            }
            return null
        }
        
        // Local files and file:// URIs - return directly if writable
        val localPath = resolveLocalPath(mediaFile.path)
        if (localPath != null) {
            val f = File(localPath)
            if (f.exists() && f.canWrite()) return f
            Timber.w("prepareFileForWrite: Local file not writable: $localPath")
            return null
        }
        
        // Network files - download and mark for upload
        return downloadNetworkFileForWrite(mediaFile)
    }
    
    fun isRemotePath(path: String): Boolean = REMOTE_SCHEMES.any { path.startsWith(it) }

    private fun isFlatCloudPath(path: String): Boolean =
        path.startsWith(CLOUD_SCHEME) && '/' !in path.removePrefix(CLOUD_SCHEME).substringAfter('/')

    /**
     * Upload edited temp file back to network location
     */
    suspend fun uploadEditedFile(mediaFile: MediaFile, tempFile: File): Boolean {
        return withContext(Dispatchers.IO) {
            val networkPath = mediaFile.path
            // A flat cloud path (and any Dropbox path) addresses the file itself: it is updated in place,
            // since there is no parent folder to upload into.
            if (isFlatCloudPath(networkPath) || networkPath.startsWith(DROPBOX_PREFIX)) {
                Timber.d("FMSAND-5985: text editor overwrites the cloud file in place")
                return@withContext try {
                    resolvedCloudFileOperationHandler.overwriteFile(networkPath, tempFile, mediaFile.name)
                } catch (e: IOException) {
                    Timber.e(e, "Failed to overwrite the cloud file")
                    false
                }
            }
            // The handlers name the upload after the source file, and the cache copy carries a hash name.
            val stagingDir = File(context.cacheDir, "text_upload_${System.nanoTime()}")
            try {
                stagingDir.mkdirs()
                val namedCopy = tempFile.copyTo(File(stagingDir, networkPath.substringAfterLast("/")))
                // Extract parent directory from network path
                val parentPath = networkPath.substringBeforeLast("/")
                
                // Create dummy destination folder for FileOperation
                val destinationFolder = object : File(parentPath) {
                    override fun getAbsolutePath(): String = parentPath
                    override fun getPath(): String = parentPath
                }
                
                val copyOperation = FileOperation.Copy(
                    sources = listOf(namedCopy),
                    destination = destinationFolder,
                    overwrite = true
                )
                
                val result = when {
                    networkPath.startsWith("smb://") -> resolvedSmbFileOperationHandler.executeCopy(copyOperation)
                    networkPath.startsWith("sftp://") -> resolvedSftpFileOperationHandler.executeCopy(copyOperation)
                    networkPath.startsWith("ftp://") -> resolvedFtpFileOperationHandler.executeCopy(copyOperation)
                    networkPath.startsWith("cloud://") -> resolvedCloudFileOperationHandler.executeCopy(copyOperation)
                    else -> {
                        Timber.e("Unsupported protocol for upload: $networkPath")
                        FileOperationResult.Failure("Unsupported protocol")
                    }
                }
                
                when (result) {
                    is FileOperationResult.Success -> {
                        Timber.d("Successfully uploaded edited file to $networkPath")
                        true
                    }
                    else -> {
                        Timber.e("Failed to upload edited file: $result")
                        false
                    }
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("Failed to upload edited file")
                false
            } finally {
                stagingDir.deleteRecursively()
            }
        }
    }
    
    /**
     * Clear editing temp file tracking
     */
    fun clearEditingCache() {
        currentEditingFile = null
        currentEditingTempFile?.delete()
        currentEditingTempFile = null
    }
    
    // ========== Private Helper Methods ==========
    
    private suspend fun downloadNetworkFileForRead(mediaFile: MediaFile): File {
        return withContext(Dispatchers.IO) {
            // Check UnifiedFileCache first (reuses files from player/metadata extraction)
            val cachedFile = resolvedUnifiedCache.getCachedFile(mediaFile.path, mediaFile.size)
            if (cachedFile != null) {
                Timber.d("NetworkFileManager: Reusing cached file for viewing: ${mediaFile.name} (${mediaFile.size / 1024 / 1024} MB)")
                return@withContext cachedFile
            }
            
            // Legacy check: For PDFs, check old pdf_thumbnails cache (for backward compatibility)
            if (mediaFile.type == com.sza.fastmediasorter.domain.model.MediaType.PDF) {
                val pdfCacheDir = File(context.cacheDir, "pdf_thumbnails")
                val cacheKey = "${mediaFile.path.hashCode()}_${mediaFile.size}"
                val cachedPdfFile = File(pdfCacheDir, "$cacheKey.pdf")
                
                // Reuse cached PDF if exists and size matches (validation)
                if (cachedPdfFile.exists() && cachedPdfFile.length() == mediaFile.size) {
                    Timber.d("NetworkFileManager: Migrating PDF from old cache to UnifiedFileCache: ${cachedPdfFile.absolutePath}")
                    // Store in UnifiedFileCache for future use
                    resolvedUnifiedCache.putFile(mediaFile.path, mediaFile.size, cachedPdfFile)
                    return@withContext cachedPdfFile
                } else if (cachedPdfFile.exists()) {
                    Timber.w("NetworkFileManager: Cached PDF size mismatch - deleting stale cache file")
                    cachedPdfFile.delete()
                }
            }
            
            // Not in cache - download to a staging file and promote atomically on completion
            val stagingFile = resolvedUnifiedCache.createStagingFile(mediaFile.path, mediaFile.size)
            var committed = false
            
            val path = mediaFile.path
            try {
                when {
                    path.startsWith("smb://") -> downloadSmbFileForRead(path, stagingFile)
                    path.startsWith("sftp://") -> downloadSftpFileForRead(path, stagingFile)
                    path.startsWith("ftp://") -> downloadFtpFileForRead(path, stagingFile)
                    path.startsWith("cloud://") -> downloadCloudFileForRead(path, stagingFile)
                    else -> throw IllegalArgumentException("Unsupported protocol: $path")
                }
                
                if (stagingFile.exists()) {
                    val cacheFile = resolvedUnifiedCache.commitStagingFile(mediaFile.path, mediaFile.size, stagingFile)
                    committed = true
                    Timber.d("NetworkFileManager: Downloaded and cached file: ${mediaFile.name} (${cacheFile.length() / 1024 / 1024} MB)")
                    cacheFile
                } else {
                    throw java.io.IOException("Download failed: File not created")
                }
            } catch (e: IllegalArgumentException) {
                Timber.w("NetworkFileManager: Unsupported protocol for download: ${mediaFile.path} (${e.message})")
                throw e
            } catch (e: Exception) {
                e.errorUnlessCancellation("Error downloading network file")
                throw e
            } finally {
                if (!committed) {
                    stagingFile.delete()
                }
            }
        }
    }
    
    private suspend fun downloadNetworkFileForWrite(mediaFile: MediaFile): File {
        // Download file first
        val tempFile = downloadNetworkFileForRead(mediaFile)
        
        // Track for upload after editing
        currentEditingFile = mediaFile
        currentEditingTempFile = tempFile
        
        return tempFile
    }
    
    private suspend fun downloadSmbFileForRead(path: String, tempFile: File) {
        val resource = callback.getCurrentResource() ?: throw IllegalStateException("Resource not found")
        if (resource.credentialsId == null) throw IllegalStateException("Credentials not found")
        
        val credentials = resolvedCredentialsRepository.getByCredentialId(resource.credentialsId) ?: throw IllegalStateException("Credentials not found in DB")
        // Encode # before parsing to prevent it being treated as fragment identifier
        val encodedPath = path.replace("#", "%23")
        val uri = android.net.Uri.parse(encodedPath)
        val host = uri.host ?: throw IllegalArgumentException("Invalid host")
        val pathSegments = uri.pathSegments
        if (pathSegments == null || pathSegments.size < 2) throw IllegalArgumentException("Invalid path")
        
        val shareName = pathSegments[0]
        val filePath = "/" + pathSegments.drop(1).joinToString("/")
        
        tempFile.outputStream().use { outputStream ->
            val result = resolvedSmbClient.downloadFile(
                SmbConnectionInfo(
                    server = host,
                    shareName = shareName,
                    username = credentials.username,
                    password = credentials.password,
                    domain = credentials.domain,
                    port = if (uri.port > 0) uri.port else 445
                ),
                remotePath = filePath,
                localOutputStream = outputStream
            )
            if (result !is SmbResult.Success) {
                val error = (result as? SmbResult.Error)?.exception?.message ?: "Unknown SMB error"
                throw java.io.IOException("SMB Download failed: $error")
            }
        }
    }
    
    private suspend fun downloadSftpFileForRead(path: String, tempFile: File) {
        val resource = callback.getCurrentResource() ?: throw IllegalStateException("Resource not found")
        if (resource.credentialsId == null) throw IllegalStateException("Credentials not found")
        
        val credentials = resolvedCredentialsRepository.getByCredentialId(resource.credentialsId) ?: throw IllegalStateException("Credentials not found in DB")
        // Encode # before parsing to prevent it being treated as fragment identifier
        val encodedPath = path.replace("#", "%23")
        val uri = android.net.Uri.parse(encodedPath)
        val host = uri.host ?: throw IllegalArgumentException("Invalid host")
        val port = if (uri.port > 0) uri.port else 22
        val sftpPath = uri.path ?: throw IllegalArgumentException("Invalid path")
        
        tempFile.outputStream().use { outputStream ->
            val connectionInfo = SftpClient.SftpConnectionInfo(
                host = host,
                port = port,
                username = credentials.username,
                password = credentials.password
            )
            val result = resolvedSftpClient.downloadFile(connectionInfo, sftpPath, outputStream)
            if (!result.isSuccess) {
                throw java.io.IOException("SFTP Download failed: ${result.exceptionOrNull()?.message}")
            }
        }
    }
    
    private suspend fun downloadFtpFileForRead(path: String, tempFile: File) {
        val resource = callback.getCurrentResource() ?: throw IllegalStateException("Resource not found")
        if (resource.credentialsId == null) throw IllegalStateException("Credentials not found")
        
        val credentials = resolvedCredentialsRepository.getByCredentialId(resource.credentialsId) ?: throw IllegalStateException("Credentials not found in DB")
        // Encode # before parsing to prevent it being treated as fragment identifier
        val encodedPath = path.replace("#", "%23")
        val uri = android.net.Uri.parse(encodedPath)
        val host = uri.host ?: throw IllegalArgumentException("Invalid host")
        val port = if (uri.port > 0) uri.port else 21
        val ftpPath = uri.path ?: throw IllegalArgumentException("Invalid path")
        
        resolvedFtpClient.connect(host, port, credentials.username, credentials.password)
        try {
            tempFile.outputStream().use { outputStream ->
                val result = resolvedFtpClient.downloadFile(ftpPath, outputStream)
                if (!result.isSuccess) {
                    throw java.io.IOException("FTP Download failed: ${result.exceptionOrNull()?.message}")
                }
            }
        } finally {
            resolvedFtpClient.disconnect()
        }
    }
    
    private suspend fun downloadCloudFileForRead(path: String, tempFile: File) {
        Timber.d("FMSAND-5987: reading a cloud file in the account of its path")
        resolvedCloudFileOperationHandler.downloadForRead(path, tempFile)
    }

    internal companion object {
        private const val FILE_SCHEME_PREFIX = "file://"
        private const val CLOUD_SCHEME = "cloud://"
        private const val DROPBOX_PREFIX = "cloud://dropbox"
        private val REMOTE_SCHEMES = listOf("smb://", "sftp://", "ftp://", CLOUD_SCHEME)

        /**
         * Resolves a local path or `file://` URI string to a filesystem path, or returns null
         * for non-local schemes (content://, http://, smb://, etc.).
         *
         * Uses [java.net.URI] so callers and tests run on the JVM without Android framework stubs.
         */
        internal fun resolveLocalPath(rawPath: String): String? = when {
            rawPath.startsWith("/") -> rawPath
            !rawPath.startsWith(FILE_SCHEME_PREFIX, ignoreCase = true) -> null
            else -> try {
                val uri = java.net.URI(rawPath)
                val authority = uri.rawAuthority
                val isLocalAuthority = authority.isNullOrEmpty() || authority.equals("localhost", ignoreCase = true)
                if (uri.scheme.equals("file", ignoreCase = true) && isLocalAuthority) {
                    uri.path?.takeIf { it.startsWith("/") }
                } else {
                    null
                }
            } catch (e: java.net.URISyntaxException) {
                Timber.w(e, "NetworkFileManager: invalid file:// URI syntax: $rawPath")
                // Fallback for unencoded spaces or brackets delivered by legacy ACTION_VIEW intents.
                rawPath.substring(FILE_SCHEME_PREFIX.length)
                    .substringBefore('?')
                    .substringBefore('#')
                    .takeIf { it.startsWith("/") }
            }
        }
    }
}
