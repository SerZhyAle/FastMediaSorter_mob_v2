package com.sza.fastmediasorter.data.remote.ftp

import android.content.Context
import com.sza.fastmediasorter.core.util.MediaFileIntegrity
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.CloudListingPageCache
import com.sza.fastmediasorter.data.common.MediaTypeUtils
import com.sza.fastmediasorter.data.network.ConnectionThrottleManager
import com.sza.fastmediasorter.data.network.exceptions.LocalNetworkPermissionDeniedException
import com.sza.fastmediasorter.data.transfer.trash.TrashFolderContract
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.usecase.MediaFilePage
import com.sza.fastmediasorter.domain.usecase.MediaScanner
import com.sza.fastmediasorter.domain.usecase.SizeFilter
import com.sza.fastmediasorter.utils.FtpPathUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * MediaScanner implementation for FTP network resources.
 * Scans remote FTP servers for media files using FtpClient.
 */
@Singleton
class FtpMediaScanner @Inject constructor(
    private val ftpClient: FtpClient,
    private val credentialsRepository: NetworkCredentialsRepository,
    @ApplicationContext private val context: Context
) : MediaScanner {

    private val listingCache = CloudListingPageCache()

    // FtpClient owns a single sharedClient connection, so lazy counts must serialize connect/disconnect.
    private val countMutex = Mutex()

    override suspend fun scanFolder(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean,
        onProgress: com.sza.fastmediasorter.domain.usecase.ScanProgressCallback?
    ): List<MediaFile> = withContext(Dispatchers.IO) {
        if (!PermissionHelper.hasLocalNetworkPermission(context)) {
            throw LocalNetworkPermissionDeniedException()
        }
        try {
            Timber.d("FTP scanFolder start: hasCredentials=${!credentialsId.isNullOrBlank()}")

            // Parse path format: ftp://server:port/remotePath
            val connectionInfo = parseFtpPath(path, credentialsId) ?: run {
                Timber.w("Invalid FTP path format: $path")
                return@withContext emptyList()
            }

            Timber.d(
                "FTP connection info: host=${connectionInfo.host}, port=${connectionInfo.port}, " +
                    "hasUser=${connectionInfo.username.isNotBlank()}, remotePath=${connectionInfo.remotePath}"
            )

            // Connect and list files with metadata
            val connectResult = ftpClient.connect(
                host = connectionInfo.host,
                port = connectionInfo.port,
                username = connectionInfo.username,
                password = connectionInfo.password
            )

            if (connectResult.isFailure) {
                val cause = connectResult.exceptionOrNull()
                Timber.e("Failed to connect to FTP: ${cause?.message}")
                throw IOException("FTP connection error: ${cause?.message}", cause)
            }

            // List files with metadata (size, timestamp) in remote path (throttled to avoid network overload)
            val resourceKey = "ftp://${connectionInfo.host}:${connectionInfo.port}"
            val filesResult = ConnectionThrottleManager.withThrottle(
                protocol = ConnectionThrottleManager.ProtocolLimits.FTP,
                resourceKey = resourceKey,
                highPriority = false
            ) {
                ftpClient.listFilesWithMetadata(connectionInfo.remotePath, recursive = scanSubdirectories)
            }
            ftpClient.disconnect()

            if (filesResult.isFailure) {
                val exception = filesResult.exceptionOrNull() ?: IOException("Unknown FTP error")
                Timber.e("Failed to list FTP files: ${exception.message}")
                throw IOException("FTP connection error: ${exception.message}", exception)
            }

            // Filter and convert to MediaFile with real size/date from FTPFile
            // When all 7 media types are supported (allFiles mode), treat unknown files as TEXT
            val isAllFilesMode = supportedTypes.size >= 7
            filesResult.getOrNull()?.mapNotNull { ftpFile ->
                if (TrashFolderContract.matchesTrashSegment(ftpFile.name)) {
                    return@mapNotNull null
                }

                // Skip hidden files if not requested
                if (!showHiddenFiles && ftpFile.name.startsWith(".")) {
                    return@mapNotNull null
                }

                val mediaType = MediaTypeUtils.getMediaTypeForAllFiles(ftpFile.name, isAllFilesMode)
                if (mediaType != null && supportedTypes.contains(mediaType)) {
                    val fileSize = ftpFile.size
                    val timestamp = ftpFile.timestamp?.timeInMillis ?: 0L

                    // Apply size filter if specified based on media type
                    if (sizeFilter != null) {
                        val minSize = when (mediaType) {
                            MediaType.IMAGE, MediaType.GIF -> sizeFilter.imageSizeMin
                            MediaType.VIDEO -> sizeFilter.videoSizeMin
                            MediaType.AUDIO -> sizeFilter.audioSizeMin
                            MediaType.TEXT, MediaType.PDF, MediaType.EPUB, MediaType.OFFICE_DOCUMENT -> 0L
                            MediaType.BINARY_ARCHIVE, MediaType.BINARY_DISK, MediaType.BINARY_EXECUTABLE, MediaType.BINARY_OTHER -> 0L
                        }
                        val maxSize = when (mediaType) {
                            MediaType.IMAGE, MediaType.GIF -> sizeFilter.imageSizeMax
                            MediaType.VIDEO -> sizeFilter.videoSizeMax
                            MediaType.AUDIO -> sizeFilter.audioSizeMax
                            MediaType.TEXT, MediaType.PDF, MediaType.EPUB, MediaType.OFFICE_DOCUMENT -> Long.MAX_VALUE
                            MediaType.BINARY_ARCHIVE, MediaType.BINARY_DISK, MediaType.BINARY_EXECUTABLE, MediaType.BINARY_OTHER -> Long.MAX_VALUE
                        }

                        if (fileSize < minSize || fileSize > maxSize) {
                            return@mapNotNull null
                        }
                    }
                    val fullPath = buildFullFtpPath(connectionInfo, ftpFile.name)
                    val safeFields = MediaFileIntegrity.sanitize(
                        name = ftpFile.name,
                        path = fullPath,
                        type = mediaType,
                        sourcePath = fullPath
                    )

                    MediaFile(
                        name = safeFields.name,
                        path = safeFields.path,
                        size = fileSize,
                        createdDate = timestamp,
                        type = safeFields.type,
                        metadataState = safeFields.metadataState
                    )
                } else {
                    null
                }
            } ?: emptyList()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Error scanning FTP folder: $path")
            // An unanswered server must not read as an empty folder.
            throw e
        }
    }

    override suspend fun scanFolderPaged(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        offset: Int,
        limit: Int,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean
    ): MediaFilePage = withContext(Dispatchers.IO) {
        if (!PermissionHelper.hasLocalNetworkPermission(context)) {
            throw LocalNetworkPermissionDeniedException()
        }
        try {
            val connectionInfo = parseFtpPath(path, credentialsId) ?: run {
                Timber.w("Invalid FTP path format: $path")
                throw IllegalArgumentException("Invalid FTP path format: $path")
            }

            val safeLimit = limit.coerceAtLeast(1)
            if (offset > 0) {
                val listingKey = CloudListingPageCache.Key(
                    path,
                    supportedTypes,
                    sizeFilter,
                    scanSubdirectories,
                    showHiddenFiles
                )
                // The second page always re-lists, so a listing left by an earlier session is never
                // spliced onto a first page that was just fetched fresh.
                val reuseMaxAgeMs = if (offset > safeLimit) PAGE_REUSE_MAX_AGE_MS else null
                return@withContext sliceFromListing(connectionInfo, listingKey, offset, safeLimit, reuseMaxAgeMs)
            }

            val connectResult = ftpClient.connect(
                host = connectionInfo.host,
                port = connectionInfo.port,
                username = connectionInfo.username,
                password = connectionInfo.password
            )

            if (connectResult.isFailure) {
                val cause = connectResult.exceptionOrNull()
                Timber.e("Failed to connect to FTP for paged scan: ${cause?.message}")
                throw IOException("FTP connection error: ${cause?.message}", cause)
            }

            val resourceKey = "ftp://${connectionInfo.host}:${connectionInfo.port}"
            val batchSize = (safeLimit * 3).coerceIn(100, 1000)

            val pageFiles = mutableListOf<MediaFile>()
            var filteredSkipped = 0
            var rawOffset = 0
            var rawHasMore = true

            while (rawHasMore && pageFiles.size <= safeLimit && kotlinx.coroutines.currentCoroutineContext().isActive) {
                val batchResult = ConnectionThrottleManager.withThrottle(
                    protocol = ConnectionThrottleManager.ProtocolLimits.FTP,
                    resourceKey = resourceKey,
                    highPriority = false
                ) {
                    ftpClient.listFilesWithMetadataPaged(
                        remotePath = connectionInfo.remotePath,
                        offset = rawOffset,
                        limit = batchSize + 1,
                        recursive = scanSubdirectories
                    )
                }

                if (batchResult.isFailure) {
                    val cause = batchResult.exceptionOrNull()
                    Timber.e("Failed to list FTP files (paged batch): ${cause?.message}")
                    ftpClient.disconnect()
                    throw IOException("FTP connection error: ${cause?.message}", cause)
                }

                val rawBatch = batchResult.getOrNull().orEmpty()
                rawHasMore = rawBatch.size > batchSize
                // An empty batch needs no early break: rawHasMore is already false and the size check
                // below ends the loop.
                val candidateFiles = rawBatch.take(batchSize)

                candidateFiles.forEach { ftpFile ->
                    val mediaFile = toMediaFileOrNull(
                        ftpFile = ftpFile,
                        connectionInfo = connectionInfo,
                        supportedTypes = supportedTypes,
                        sizeFilter = sizeFilter,
                        showHiddenFiles = showHiddenFiles
                    ) ?: return@forEach

                    if (filteredSkipped < offset) {
                        filteredSkipped++
                    } else if (pageFiles.size < safeLimit + 1) {
                        pageFiles.add(mediaFile)
                    }
                }

                rawOffset += candidateFiles.size
                if (candidateFiles.size < batchSize) {
                    rawHasMore = false
                }
            }

            ftpClient.disconnect()

            val hasMore = pageFiles.size > safeLimit || rawHasMore
            val resultFiles = pageFiles.take(safeLimit)

            Timber.d(
                "FtpMediaScanner paged(native): offset=$offset, limit=$limit, returned=${resultFiles.size}, hasMore=$hasMore, rawOffset=$rawOffset"
            )
            MediaFilePage(resultFiles, hasMore)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Error scanning FTP folder (paged): $path")
            throw e
        }
    }

    override suspend fun getFileCount(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean
    ): Int = withContext(Dispatchers.IO) {
        try {
            Timber.d("FTP getFileCount: path=$path")

            val connectionInfo = parseFtpPath(path, credentialsId) ?: run {
                Timber.w("Invalid FTP path format: $path")
                throw IllegalArgumentException("Invalid FTP path format: $path")
            }

            val connectResult = ftpClient.connect(
                host = connectionInfo.host,
                port = connectionInfo.port,
                username = connectionInfo.username,
                password = connectionInfo.password
            )

            // A failed count throws, so a caller keeps the stored number instead of writing 0.
            if (connectResult.isFailure) {
                val cause = connectResult.exceptionOrNull()
                Timber.e("Failed to connect to FTP for file count: ${cause?.message}")
                throw IOException("FTP connection error: ${cause?.message}", cause)
            }

            val resourceKey = "ftp://${connectionInfo.host}:${connectionInfo.port}"
            val filesResult = ConnectionThrottleManager.withThrottle(
                protocol = ConnectionThrottleManager.ProtocolLimits.FTP,
                resourceKey = resourceKey,
                highPriority = false
            ) {
                ftpClient.listFilesWithMetadata(connectionInfo.remotePath, recursive = scanSubdirectories)
            }
            ftpClient.disconnect()

            if (filesResult.isFailure) {
                val cause = filesResult.exceptionOrNull()
                Timber.e("Failed to list FTP files for count: ${cause?.message}")
                throw IOException("FTP connection error: ${cause?.message}", cause)
            }

            // Count only matching files without creating MediaFile objects
            val isAllFilesMode = supportedTypes.size >= 7
            val count = filesResult.getOrNull()?.count { ftpFile ->
                val mediaType = MediaTypeUtils.getMediaTypeForAllFiles(ftpFile.name, isAllFilesMode)
                if (mediaType == null || !supportedTypes.contains(mediaType)) {
                    false
                } else if (sizeFilter == null) {
                    true
                } else {
                    val fileSize = ftpFile.size
                    val minSize = when (mediaType) {
                        MediaType.IMAGE, MediaType.GIF -> sizeFilter.imageSizeMin
                        MediaType.VIDEO -> sizeFilter.videoSizeMin
                        MediaType.AUDIO -> sizeFilter.audioSizeMin
                        MediaType.TEXT, MediaType.PDF, MediaType.EPUB, MediaType.OFFICE_DOCUMENT -> 0L
                        MediaType.BINARY_ARCHIVE, MediaType.BINARY_DISK, MediaType.BINARY_EXECUTABLE, MediaType.BINARY_OTHER -> 0L
                    }
                    val maxSize = when (mediaType) {
                        MediaType.IMAGE, MediaType.GIF -> sizeFilter.imageSizeMax
                        MediaType.VIDEO -> sizeFilter.videoSizeMax
                        MediaType.AUDIO -> sizeFilter.audioSizeMax
                        MediaType.TEXT, MediaType.PDF, MediaType.EPUB, MediaType.OFFICE_DOCUMENT -> Long.MAX_VALUE
                        MediaType.BINARY_ARCHIVE, MediaType.BINARY_DISK, MediaType.BINARY_EXECUTABLE, MediaType.BINARY_OTHER -> Long.MAX_VALUE
                    }
                    fileSize in minSize..maxSize
                }
            } ?: 0

            Timber.d("FTP getFileCount result: $count files")
            count
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Error counting FTP files in: $path")
            throw e
        }
    }

    override suspend fun listDirectoryContents(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        showHiddenFiles: Boolean
    ): List<MediaFile> = withContext(Dispatchers.IO) {
        try {
            Timber.d("FTP listDirectoryContents: path=$path, credentialsId=$credentialsId")

            val connectionInfo = parseFtpPath(path, credentialsId) ?: run {
                Timber.w("Invalid FTP path format: $path")
                return@withContext emptyList()
            }

            val connectResult = ftpClient.connect(
                host = connectionInfo.host,
                port = connectionInfo.port,
                username = connectionInfo.username,
                password = connectionInfo.password
            )

            if (connectResult.isFailure) {
                val cause = connectResult.exceptionOrNull()
                Timber.e("Failed to connect to FTP: ${cause?.message}")
                throw IOException("FTP connection error: ${cause?.message}", cause)
            }

            // List files with metadata (non-recursive)
            val resourceKey = "ftp://${connectionInfo.host}:${connectionInfo.port}"
            val filesResult = try {
                ConnectionThrottleManager.withThrottle(
                    protocol = ConnectionThrottleManager.ProtocolLimits.FTP,
                    resourceKey = resourceKey,
                    highPriority = false
                ) {
                    ftpClient.listFilesWithMetadata(connectionInfo.remotePath, recursive = false)
                }
            } finally {
                withContext(NonCancellable) { ftpClient.disconnect() }
            }

            if (filesResult.isFailure) {
                val cause = filesResult.exceptionOrNull()
                Timber.e("Failed to list FTP directory contents: ${cause?.message}")
                throw IOException("FTP connection error: ${cause?.message}", cause)
            }

            val isAllFilesMode = supportedTypes.size >= 7
            filesResult.getOrNull()?.mapNotNull { ftpFile ->
                val fileName = ftpFile.name

                // Skip hidden files if not requested
                if (!showHiddenFiles && fileName.startsWith(".")) {
                    return@mapNotNull null
                }

                if (ftpFile.isDirectory) {
                    if (TrashFolderContract.matchesTrashSegment(fileName)) {
                        return@mapNotNull null
                    }

                    val fullPath = buildFullFtpPath(connectionInfo, fileName)
                    val safeFields = MediaFileIntegrity.sanitize(
                        name = fileName,
                        path = fullPath,
                        type = MediaType.IMAGE,
                        sourcePath = fullPath
                    )

                    MediaFile(
                        name = safeFields.name,
                        path = safeFields.path,
                        size = 0L,
                        createdDate = ftpFile.timestamp?.timeInMillis ?: 0L,
                        type = safeFields.type, // Placeholder for directories
                        isDirectory = true,
                        childCount = null,
                        metadataState = safeFields.metadataState
                    )
                } else {
                    // Regular file
                    val mediaType = MediaTypeUtils.getMediaTypeForAllFiles(fileName, isAllFilesMode)
                    if (mediaType != null && supportedTypes.contains(mediaType)) {
                        val fileSize = ftpFile.size
                        if (sizeFilter == null || MediaTypeUtils.isFileSizeInRange(fileSize, mediaType, sizeFilter)) {
                            val fullPath = buildFullFtpPath(connectionInfo, fileName)
                            val safeFields = MediaFileIntegrity.sanitize(
                                name = fileName,
                                path = fullPath,
                                type = mediaType,
                                sourcePath = fullPath
                            )
                            MediaFile(
                                name = safeFields.name,
                                path = safeFields.path,
                                size = fileSize,
                                createdDate = ftpFile.timestamp?.timeInMillis ?: 0L,
                                type = safeFields.type,
                                isDirectory = false,
                                metadataState = safeFields.metadataState
                            )
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
            }?.sortedWith(
                // Sort: folders first, then by name
                compareBy<MediaFile> { !it.isDirectory }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            ) ?: emptyList()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Error listing FTP directory contents: $path")
            throw e
        }
    }

    override suspend fun isWritable(path: String, credentialsId: String?): Boolean = withContext(Dispatchers.IO) {
        try {
            Timber.d("FTP isWritable: path=$path, credentialsId=$credentialsId")

            val connectionInfo = parseFtpPath(path, credentialsId) ?: run {
                Timber.w("Invalid FTP path format for isWritable: $path")
                return@withContext false
            }

            val connectResult = ftpClient.connect(
                host = connectionInfo.host,
                port = connectionInfo.port,
                username = connectionInfo.username,
                password = connectionInfo.password
            )

            if (connectResult.isFailure) {
                Timber.e("Failed to connect to FTP for writable check")
                return@withContext false
            }

            // For FTP we can't easily check permissions without attempting write
            // Assume writable if connection succeeds
            ftpClient.disconnect()
            Timber.d("FTP isWritable result: true")
            true
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Error checking FTP writable: $path")
            false
        }
    }

    private suspend fun parseFtpPath(path: String, credentialsId: String?): ConnectionInfo? {
        Timber.d("Parsing FTP path: $path, credentialsId=$credentialsId")

        // Parse path using utility
        val pathInfo = FtpPathUtils.parseFtpPath(path) ?: run {
            Timber.w("Failed to parse FTP path")
            return null
        }
        val (host, port, remotePath) = pathInfo

        Timber.d("Parsed FTP URL: host=$host, port=$port, remotePath=$remotePath")

        if (credentialsId == null) {
            Timber.w("No credentials ID provided for FTP connection")
            return null
        }

        val credentials = credentialsRepository.getByCredentialId(credentialsId)
        if (credentials == null) {
            Timber.w("Credentials not found for ID: $credentialsId")
            return null
        }

        Timber.d("Found credentials: type=${credentials.type}, username=${credentials.username}")

        return ConnectionInfo(
            host = host,
            port = port,
            username = credentials.username,
            password = credentials.password,
            remotePath = remotePath
        )
    }

    private fun buildFullFtpPath(connectionInfo: ConnectionInfo, fileName: String): String {
        val cleanRemotePath = connectionInfo.remotePath.trim('/')
        val cleanFileName = fileName.trimStart('/')

        // If remotePath is empty (was "/"), don't add extra slash
        // The slash after the port is required even when the path is set: parseFtpPath strips the leading
        // slash, so a bare concatenation yields "host:2121big/..." and the port falls back to 21 on copy.
        val fullPath = if (cleanRemotePath.isEmpty()) {
            "ftp://${connectionInfo.host}:${connectionInfo.port}/$cleanFileName"
        } else {
            "ftp://${connectionInfo.host}:${connectionInfo.port}/$cleanRemotePath/$cleanFileName"
        }

        // Verbose logging - too noisy for large file lists
        // Timber.d("buildFullFtpPath: remotePath='${connectionInfo.remotePath}', fileName='$fileName' -> '$fullPath'")
        return fullPath
    }

    override suspend fun countDirectoryChildren(
        path: String,
        credentialsId: String?,
        showHiddenFiles: Boolean
    ): Int? = withContext(Dispatchers.IO) {
        if (!PermissionHelper.hasLocalNetworkPermission(context)) {
            return@withContext null
        }
        try {
            val connectionInfo = parseFtpPath(path, credentialsId) ?: return@withContext null
            val resourceKey = "ftp://${connectionInfo.host}:${connectionInfo.port}"
            countMutex.withLock {
                val connectResult = ftpClient.connect(
                    host = connectionInfo.host,
                    port = connectionInfo.port,
                    username = connectionInfo.username,
                    password = connectionInfo.password
                )
                if (connectResult.isFailure) {
                    Timber.w("FTP countDirectoryChildren failed to connect for %s", path)
                    return@withLock null
                }
                val result = try {
                    ConnectionThrottleManager.withThrottle(
                        protocol = ConnectionThrottleManager.ProtocolLimits.FTP,
                        resourceKey = resourceKey,
                        highPriority = false
                    ) {
                        ftpClient.listFilesWithMetadata(connectionInfo.remotePath, recursive = false)
                    }
                } finally {
                    withContext(NonCancellable) { ftpClient.disconnect() }
                }
                result.getOrNull()?.count { entry ->
                    (showHiddenFiles || !entry.name.startsWith(".")) &&
                        !(entry.isDirectory && TrashFolderContract.matchesTrashSegment(entry.name))
                }
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "FTP countDirectoryChildren error for %s", path)
            null
        }
    }

    /**
     * Pages after the first are sliced from one full listing instead of each re-walking the folder
     * from the start to skip [offset] files; the full walk shares the native paged traversal order.
     */
    private suspend fun sliceFromListing(
        connectionInfo: ConnectionInfo,
        key: CloudListingPageCache.Key,
        offset: Int,
        limit: Int,
        reuseMaxAgeMs: Long?
    ): MediaFilePage {
        val allFiles = listingCache.getOrLoad(key, reuseMaxAgeMs) { listAllMediaFiles(connectionInfo, key) }
        val start = offset.coerceAtMost(allFiles.size)
        val end = (offset + limit).coerceAtMost(allFiles.size)
        Timber.d("FtpMediaScanner paged(listing): offset=$offset, limit=$limit, total=${allFiles.size}")
        return MediaFilePage(allFiles.subList(start, end).toList(), end < allFiles.size)
    }

    private suspend fun listAllMediaFiles(
        connectionInfo: ConnectionInfo,
        key: CloudListingPageCache.Key
    ): List<MediaFile> {
        val connectResult = ftpClient.connect(
            host = connectionInfo.host,
            port = connectionInfo.port,
            username = connectionInfo.username,
            password = connectionInfo.password
        )
        if (connectResult.isFailure) {
            val cause = connectResult.exceptionOrNull()
            Timber.e("Failed to connect to FTP for paged listing: ${cause?.message}")
            throw IOException("FTP connection error: ${cause?.message}", cause)
        }
        val filesResult = ConnectionThrottleManager.withThrottle(
            protocol = ConnectionThrottleManager.ProtocolLimits.FTP,
            resourceKey = "ftp://${connectionInfo.host}:${connectionInfo.port}",
            highPriority = false
        ) {
            ftpClient.listFilesWithMetadata(connectionInfo.remotePath, recursive = key.scanSubdirectories)
        }
        ftpClient.disconnect()
        filesResult.exceptionOrNull()?.let {
            Timber.e("Failed to list FTP files (paged listing): ${it.message}")
            throw IOException("FTP connection error: ${it.message}", it)
        }
        return filesResult.getOrNull().orEmpty().mapNotNull { ftpFile ->
            toMediaFileOrNull(ftpFile, connectionInfo, key.supportedTypes, key.sizeFilter, key.showHiddenFiles)
        }
    }

    private fun toMediaFileOrNull(
        ftpFile: org.apache.commons.net.ftp.FTPFile,
        connectionInfo: ConnectionInfo,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        showHiddenFiles: Boolean
    ): MediaFile? {
        if (TrashFolderContract.matchesTrashSegment(ftpFile.name)) return null
        if (!showHiddenFiles && ftpFile.name.startsWith(".")) return null

        val isAllFilesMode = supportedTypes.size >= 7
        val mediaType = MediaTypeUtils.getMediaTypeForAllFiles(ftpFile.name, isAllFilesMode)
        if (mediaType == null || !supportedTypes.contains(mediaType)) return null

        val fileSize = ftpFile.size
        if (sizeFilter != null && !MediaTypeUtils.isFileSizeInRange(fileSize, mediaType, sizeFilter)) {
            return null
        }

        val fullPath = buildFullFtpPath(connectionInfo, ftpFile.name)
        val safeFields = MediaFileIntegrity.sanitize(
            name = ftpFile.name,
            path = fullPath,
            type = mediaType,
            sourcePath = fullPath
        )

        return MediaFile(
            name = safeFields.name,
            path = safeFields.path,
            size = fileSize,
            createdDate = ftpFile.timestamp?.timeInMillis ?: 0L,
            type = safeFields.type,
            metadataState = safeFields.metadataState
        )
    }

    private data class ConnectionInfo(
        val host: String,
        val port: Int,
        val username: String,
        val password: String,
        val remotePath: String
    )

    private companion object {
        const val PAGE_REUSE_MAX_AGE_MS = 5L * 60L * 1000L
    }
}
