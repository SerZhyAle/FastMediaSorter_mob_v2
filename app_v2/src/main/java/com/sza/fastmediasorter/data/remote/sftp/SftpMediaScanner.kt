package com.sza.fastmediasorter.data.remote.sftp

import android.content.Context
import com.sza.fastmediasorter.core.util.MediaFileIntegrity
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.CloudListingPageCache
import com.sza.fastmediasorter.data.common.MediaTypeUtils
import com.sza.fastmediasorter.data.network.ConnectionThrottleManager
import com.sza.fastmediasorter.data.network.exceptions.LocalNetworkPermissionDeniedException
import com.sza.fastmediasorter.data.network.exceptions.NetworkConnectionLostException
import com.sza.fastmediasorter.data.network.exceptions.NetworkErrorClassifier
import com.sza.fastmediasorter.data.network.exceptions.NetworkTimeoutException
import com.sza.fastmediasorter.data.network.exceptions.PinRefusedFinder
import com.sza.fastmediasorter.data.network.exceptions.ScanTimeoutException
import com.sza.fastmediasorter.data.network.exceptions.WifiRequiredException
import com.sza.fastmediasorter.data.transfer.trash.TrashFolderContract
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress.forLog
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.usecase.MediaFilePage
import com.sza.fastmediasorter.domain.usecase.MediaScanner
import com.sza.fastmediasorter.domain.usecase.SizeFilter
import com.sza.fastmediasorter.utils.SftpPathUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * MediaScanner implementation for SFTP network resources.
 * Scans remote SFTP servers for media files using SftpClient.
 */
@Singleton
class SftpMediaScanner @Inject constructor(
    private val sftpClient: SftpClient,
    private val credentialsRepository: NetworkCredentialsRepository,
    private val endpointResolver: SftpEndpointResolver,
    @ApplicationContext private val context: Context
) : MediaScanner {

    private val listingCache = CloudListingPageCache()

    // Browse explains a folder emptied by the size filter by counting it again without size bounds.
    // Over SFTP that was a second full walk, and the screen claimed "nothing here" until it ended.
    private val emptiedBySize = AtomicReference<Pair<CloudListingPageCache.Key, Int>?>(null)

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
        // A scan that fails must not leave the previous walk's count to explain it.
        emptiedBySize.set(null)
        try {
            // Parse path format: sftp://server:port/remotePath
            val initialConnectionInfo = parseSftpPath(path, credentialsId) ?: run {
                Timber.w("Invalid SFTP path format: $path")
                return@withContext emptyList()
            }

            val initialClientInfo = SftpClient.SftpConnectionInfo(
                host = initialConnectionInfo.host,
                port = initialConnectionInfo.port,
                username = initialConnectionInfo.username,
                password = initialConnectionInfo.password,
                privateKey = initialConnectionInfo.privateKey,
                passphrase = initialConnectionInfo.password.ifEmpty { null }
            )

            // List files in remote path (throttled to avoid network overload), retrying another endpoint if dead.
            val attempt = listWithEndpointFallback(initialConnectionInfo, initialClientInfo) { info, client ->
                val resourceKey = "sftp://${info.host}:${info.port}"
                listWithWatchdog(info.host) {
                    ConnectionThrottleManager.withThrottle(
                        protocol = ConnectionThrottleManager.ProtocolLimits.SFTP,
                        resourceKey = resourceKey,
                        highPriority = false
                    ) {
                        sftpClient.listFiles(client, info.remotePath, recursive = scanSubdirectories)
                    }
                }
            }
            val connectionInfo = attempt.connectionInfo
            val clientInfo = attempt.clientInfo
            val filesResult = attempt.result

            if (filesResult.isFailure) {
                val e = filesResult.exceptionOrNull() ?: IOException("Unknown SFTP error")
                PinRefusedFinder.find(e)?.let { refused ->
                    Timber.w("Failed to list SFTP files (PIN refused): ${refused.message}")
                    throw refused
                }
                Timber.e("Failed to list SFTP files: ${e.message}")
                throw IOException("SFTP error: ${e.message}", e)
            }

            // Filter and convert to MediaFile
            // When all 7 media types are supported (allFiles mode), treat unknown files as TEXT
            val isAllFilesMode = supportedTypes.size >= 7
            var processedCount = 0
            var sizeRejectedCount = 0
            val mediaFiles = mutableListOf<MediaFile>()
            for (listing in filesResult.getOrNull() ?: emptyList()) {
                // Extract just the filename from the full path
                val fileName = listing.path.substringAfterLast('/')

                if (TrashFolderContract.matchesTrashSegment(fileName)) {
                    continue
                }

                // Skip hidden files if not requested
                if (!showHiddenFiles && fileName.startsWith(".")) {
                    continue
                }

                // Skip directories (already excluded by listFiles in recursive mode, guard for safety)
                if (listing.isDirectory) {
                    continue
                }

                val mediaType = MediaTypeUtils.getMediaTypeForAllFiles(fileName, isAllFilesMode)
                if (mediaType != null && supportedTypes.contains(mediaType)) {
                    val fullPath = "sftp://${connectionInfo.host}:${connectionInfo.port}${listing.path}"

                    // Use attrs from listFiles() - no extra stat() round-trip needed.
                    // Fallback to stat() only if size is zero and a minimum size filter is active
                    // (rare: non-standard SFTP servers may omit attrs in ls response).
                    val fileSize: Long
                    val fileDate: Long
                    val needsSizeForFilter = sizeFilter != null && when (mediaType) {
                        MediaType.IMAGE -> sizeFilter.imageSizeMin > 0
                        MediaType.VIDEO -> sizeFilter.videoSizeMin > 0
                        MediaType.AUDIO -> sizeFilter.audioSizeMin > 0
                        MediaType.GIF -> sizeFilter.imageSizeMin > 0
                        else -> false
                    }
                    if (listing.size <= 0L && needsSizeForFilter) {
                        val attrsResult = sftpClient.stat(clientInfo, listing.path)
                        if (attrsResult.isFailure || attrsResult.getOrNull() == null) {
                            Timber.w("Fallback stat() failed for ${listing.path}, skipping")
                            continue
                        }
                        val attrs = attrsResult.getOrNull()!!
                        fileSize = attrs.size
                        fileDate = attrs.modifiedDate
                    } else {
                        fileSize = listing.size
                        fileDate = listing.modifiedDate
                    }

                    // Apply size filter if provided
                    if (sizeFilter != null) {
                        val passesFilter = when (mediaType) {
                            MediaType.IMAGE -> fileSize >= sizeFilter.imageSizeMin && fileSize <= sizeFilter.imageSizeMax
                            MediaType.VIDEO -> fileSize >= sizeFilter.videoSizeMin && fileSize <= sizeFilter.videoSizeMax
                            MediaType.AUDIO -> fileSize >= sizeFilter.audioSizeMin && fileSize <= sizeFilter.audioSizeMax
                            MediaType.GIF -> fileSize >= sizeFilter.imageSizeMin && fileSize <= sizeFilter.imageSizeMax
                            MediaType.TEXT -> true
                            MediaType.PDF -> true
                            MediaType.EPUB -> true
                            MediaType.OFFICE_DOCUMENT -> true
                            MediaType.BINARY_ARCHIVE, MediaType.BINARY_DISK, MediaType.BINARY_EXECUTABLE, MediaType.BINARY_OTHER -> true
                        }
                        if (!passesFilter) {
                            sizeRejectedCount++
                            continue
                        }
                    }

                    val safeFields = MediaFileIntegrity.sanitize(
                        name = fileName,
                        path = fullPath,
                        type = mediaType,
                        sourcePath = fullPath
                    )
                    mediaFiles.add(
                        MediaFile(
                            name = safeFields.name,
                            path = safeFields.path,
                            size = fileSize,
                            createdDate = fileDate, // Use mtime as creation date
                            type = safeFields.type,
                            metadataState = safeFields.metadataState
                        )
                    )

                    processedCount++
                    // Report progress every 10 files to keep UI responsive without excess overhead
                    if (processedCount % 10 == 0) {
                        onProgress?.onProgress(processedCount)
                    }
                }
            }

            if (sizeFilter != null && mediaFiles.isEmpty()) {
                emptiedBySize.set(
                    countKey(path, supportedTypes, scanSubdirectories, showHiddenFiles) to sizeRejectedCount
                )
            }
            mediaFiles
        } catch (e: CancellationException) {
            Timber.d("SFTP scan cancelled for path: $path")
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error scanning SFTP folder: $path")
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
    ): MediaFilePage = scanPage(
        path, supportedTypes, sizeFilter, offset, limit, credentialsId, scanSubdirectories, showHiddenFiles,
        // A later page continues the session the first page opened; the first page always re-lists.
        reuseMaxAgeMs = if (offset > 0) PAGE_REUSE_MAX_AGE_MS else null
    )

    @Suppress("LongParameterList")
    private suspend fun scanPage(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        offset: Int,
        limit: Int,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean,
        reuseMaxAgeMs: Long?
    ): MediaFilePage = withContext(Dispatchers.IO) {
        if (!PermissionHelper.hasLocalNetworkPermission(context)) {
            throw LocalNetworkPermissionDeniedException()
        }
        try {
            // Parse path format: sftp://server:port/remotePath
            val connectionInfo = parseSftpPath(path, credentialsId) ?: run {
                Timber.w("Invalid SFTP path format: $path")
                return@withContext MediaFilePage(emptyList(), false)
            }

            val clientInfo = SftpClient.SftpConnectionInfo(
                host = connectionInfo.host,
                port = connectionInfo.port,
                username = connectionInfo.username,
                password = connectionInfo.password,
                privateKey = connectionInfo.privateKey,
                passphrase = connectionInfo.password.ifEmpty { null }
            )

            val listingKey = CloudListingPageCache.Key(
                path,
                supportedTypes,
                sizeFilter,
                scanSubdirectories,
                showHiddenFiles
            )
            val allMediaFiles = listingCache.getOrLoad(listingKey, reuseMaxAgeMs) {
                listMatchingFiles(
                    connectionInfo,
                    clientInfo,
                    supportedTypes,
                    sizeFilter,
                    scanSubdirectories,
                    showHiddenFiles,
                )
            }

            val start = offset.coerceAtMost(allMediaFiles.size)
            val end = (offset + limit).coerceAtMost(allMediaFiles.size)
            val pageFiles = allMediaFiles.subList(start, end).toList()
            val hasMore = end < allMediaFiles.size

            Timber.d(
                "SftpMediaScanner paged: offset=$offset, limit=$limit, returned=${pageFiles.size}, hasMore=$hasMore"
            )
            MediaFilePage(pageFiles, hasMore)
        } catch (e: CancellationException) {
            Timber.d("SFTP paged scan cancelled for path: $path")
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error scanning SFTP folder (paged): $path")
            throw e
        }
    }

    /** Lists the folder once and keeps only the files the page filters accept, in listing order. */
    @Suppress("LongParameterList")
    private suspend fun listMatchingFiles(
        initialConnectionInfo: SftpConnectionInfo,
        initialClientInfo: SftpClient.SftpConnectionInfo,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean,
    ): List<MediaFile> {
        // List files in remote path (throttled to avoid network overload), retrying another endpoint if dead.
        val attempt = listWithEndpointFallback(initialConnectionInfo, initialClientInfo) { info, client ->
            val resourceKey = "sftp://${info.host}:${info.port}"
            listWithWatchdog(info.host) {
                ConnectionThrottleManager.withThrottle(
                    protocol = ConnectionThrottleManager.ProtocolLimits.SFTP,
                    resourceKey = resourceKey,
                    highPriority = false
                ) {
                    sftpClient.listFiles(client, info.remotePath, recursive = scanSubdirectories)
                }
            }
        }
        val connectionInfo = attempt.connectionInfo
        val clientInfo = attempt.clientInfo
        val filesResult = attempt.result
        if (filesResult.isFailure) {
            val e = filesResult.exceptionOrNull() ?: IOException("Unknown SFTP error")
            PinRefusedFinder.find(e)?.let { refused ->
                Timber.w("Failed to list SFTP files (paged, PIN refused): ${refused.message}")
                throw refused
            }
            Timber.e("Failed to list SFTP files (paged): ${e.message}")
            throw IOException("SFTP error: ${e.message}", e)
        }
        val isAllFilesMode = supportedTypes.size >= 7
        return filesResult.getOrNull().orEmpty().mapNotNull { listing ->
            val fileName = listing.path.substringAfterLast('/')
            val hidden = !showHiddenFiles && fileName.startsWith(".")
            val mediaType = MediaTypeUtils.getMediaTypeForAllFiles(fileName, isAllFilesMode)
            // listFiles in recursive mode already excludes directories; the check is a guard.
            val ignored = listing.isDirectory || TrashFolderContract.matchesTrashSegment(fileName) || hidden
            if (ignored || mediaType == null || mediaType !in supportedTypes) {
                null
            } else {
                toPagedMediaFile(connectionInfo, clientInfo, listing, mediaType, sizeFilter)
            }
        }
    }

    /**
     * Takes size and date from the listing attrs, with no stat() round-trip, except when the size is
     * zero and a minimum size filter is active - some non-standard servers omit attrs in the listing.
     */
    private suspend fun toPagedMediaFile(
        connectionInfo: SftpConnectionInfo,
        clientInfo: SftpClient.SftpConnectionInfo,
        listing: SftpFileListing,
        mediaType: MediaType,
        sizeFilter: SizeFilter?
    ): MediaFile? {
        val minSize = when (mediaType) {
            MediaType.IMAGE, MediaType.GIF -> sizeFilter?.imageSizeMin
            MediaType.VIDEO -> sizeFilter?.videoSizeMin
            MediaType.AUDIO -> sizeFilter?.audioSizeMin
            else -> null
        } ?: 0L
        val needsStat = listing.size <= 0L && minSize > 0L
        val statAttrs = if (needsStat) sftpClient.stat(clientInfo, listing.path).getOrNull() else null
        if (needsStat && statAttrs == null) Timber.w("Fallback stat() failed for ${listing.path}, skipping")
        val fileSize = statAttrs?.size ?: listing.size
        val inRange = sizeFilter == null || MediaTypeUtils.isFileSizeInRange(fileSize, mediaType, sizeFilter)
        return if ((needsStat && statAttrs == null) || !inRange) {
            null
        } else {
            val fileName = listing.path.substringAfterLast('/')
            val fullPath = "sftp://${connectionInfo.host}:${connectionInfo.port}${listing.path}"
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
                createdDate = statAttrs?.modifiedDate ?: listing.modifiedDate,
                type = safeFields.type,
                metadataState = safeFields.metadataState
            )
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
            // A count asked right beside a listing of the same folder is answered from that listing.
            // A page of exactly COUNT_LIMIT files means there are likely more (shown as ">1000").
            takeEmptiedScanCount(path, supportedTypes, sizeFilter, scanSubdirectories, showHiddenFiles) ?: scanPage(
                path, supportedTypes, sizeFilter, offset = 0, limit = COUNT_LIMIT, credentialsId,
                scanSubdirectories, showHiddenFiles, reuseMaxAgeMs = COUNT_REUSE_MAX_AGE_MS
            ).files.size
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error counting SFTP files in: $path")
            0
        }
    }

    /**
     * Answers a count without size bounds from the last [scanFolder] of the same folder when the size
     * filter left it with nothing; null when that scan cannot answer. Handed out once, so a later
     * request reads the server again.
     */
    private fun takeEmptiedScanCount(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean,
    ): Int? {
        val remembered = emptiedBySize.get() ?: return null
        val answers = (sizeFilter == null || sizeFilter == UNBOUNDED_SIZE) &&
            remembered.first == countKey(path, supportedTypes, scanSubdirectories, showHiddenFiles)
        return if (answers && emptiedBySize.compareAndSet(remembered, null)) remembered.second else null
    }

    private fun countKey(
        path: String,
        supportedTypes: Set<MediaType>,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean,
    ) =
        CloudListingPageCache.Key(
            path,
            supportedTypes,
            sizeFilter = null,
            scanSubdirectories = scanSubdirectories,
            showHiddenFiles = showHiddenFiles,
        )

    override suspend fun listDirectoryContents(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        showHiddenFiles: Boolean
    ): List<MediaFile> = withContext(Dispatchers.IO) {
        emptiedBySize.set(null)
        try {
            val initialConnectionInfo = parseSftpPath(path, credentialsId) ?: run {
                Timber.w("Invalid SFTP path format: $path")
                return@withContext emptyList()
            }

            val initialClientInfo = SftpClient.SftpConnectionInfo(
                host = initialConnectionInfo.host,
                port = initialConnectionInfo.port,
                username = initialConnectionInfo.username,
                password = initialConnectionInfo.password,
                privateKey = initialConnectionInfo.privateKey,
                passphrase = initialConnectionInfo.password.ifEmpty { null }
            )

            // List files in remote path (throttled to avoid network overload), retrying another endpoint if dead.
            val attempt = listWithEndpointFallback(initialConnectionInfo, initialClientInfo) { info, client ->
                val key = "sftp://${info.host}:${info.port}"
                ConnectionThrottleManager.withThrottle(
                    protocol = ConnectionThrottleManager.ProtocolLimits.SFTP,
                    resourceKey = key,
                    highPriority = false
                ) {
                    // includeDirectories=true so directory entries appear in the listing for the browse UI
                    sftpClient.listFiles(
                        client,
                        info.remotePath,
                        recursive = false,
                        includeDirectories = true
                    )
                }
            }
            val connectionInfo = attempt.connectionInfo
            val filesResult = attempt.result

            if (filesResult.isFailure) {
                val e = filesResult.exceptionOrNull() ?: IOException("Unknown SFTP error")
                Timber.e("Failed to list SFTP directory contents: ${e.message}")
                throw IOException("SFTP error: ${e.message}", e)
            }

            val mapped = mapSftpDirectoryListings(
                listings = filesResult.getOrNull().orEmpty(),
                connectionInfo = connectionInfo,
                supportedTypes = supportedTypes,
                sizeFilter = sizeFilter,
                showHiddenFiles = showHiddenFiles
            )
            if (sizeFilter != null && mapped.regularFileCount == 0) {
                emptiedBySize.set(
                    countKey(path, supportedTypes, scanSubdirectories = false, showHiddenFiles = showHiddenFiles) to
                        mapped.sizeRejectedCount
                )
            }
            mapped.items
        } catch (e: CancellationException) {
            Timber.d("SFTP directory listing cancelled for path: $path")
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error listing SFTP directory contents: $path")
            throw e
        }
    }

    override suspend fun countDirectoryChildren(
        path: String,
        credentialsId: String?,
        showHiddenFiles: Boolean
    ): Int? = withContext(Dispatchers.IO) {
        if (!PermissionHelper.hasLocalNetworkPermission(context)) return@withContext null
        countSftpDirectoryChildren(
            path,
            credentialsId,
            showHiddenFiles,
            ::parseSftpPath,
            ::listWithEndpointFallback
        ) { info, client ->
            sftpClient.listFiles(client, info.remotePath, recursive = false, includeDirectories = true)
        }
    }

    override suspend fun isWritable(path: String, credentialsId: String?): Boolean = withContext(Dispatchers.IO) {
        try {
            val connectionInfo = parseSftpPath(path, credentialsId) ?: return@withContext false

            // Test connection (with password or private key)
            val result = if (connectionInfo.privateKey != null) {
                sftpClient.testConnectionWithPrivateKey(
                    host = connectionInfo.host,
                    port = connectionInfo.port,
                    username = connectionInfo.username,
                    privateKey = connectionInfo.privateKey,
                    passphrase = connectionInfo.password.ifEmpty { null } // Passphrase stored in password field
                )
            } else {
                sftpClient.testConnection(
                    host = connectionInfo.host,
                    port = connectionInfo.port,
                    username = connectionInfo.username,
                    password = connectionInfo.password
                )
            }

            result.isSuccess
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error checking SFTP write access for: $path")
            false
        }
    }

    /**
     * Parse SFTP path format: sftp://server:port/remotePath
     * Retrieves credentials from database based on host
     */
    private suspend fun parseSftpPath(path: String, credentialsId: String?): SftpConnectionInfo? {
        return try {
            // Parse path using utility
            val pathInfo = SftpPathUtils.parseSftpPath(path) ?: return null
            val (rawHost, rawPort, remotePath) = pathInfo
            // S1006: reach the resource on whichever address is live now (LAN at home, WAN in transit).
            val resolved = endpointResolver.resolve(rawHost, rawPort)
            val host = resolved.host
            val port = resolved.port

            // Try to get credentials from database using credentialsId first
            val credentials = if (credentialsId != null) {
                credentialsRepository.getByCredentialId(credentialsId)
            } else {
                // Fallback to old behavior for backward compatibility; a Drive-announced address (S4110)
                // has no row of its own, so the requested address's row stands in for it.
                credentialsRepository.getByResourcePath(path)
                    ?: credentialsRepository.getByTypeServerAndPort("SFTP", host, port)
                    ?: credentialsRepository.getByTypeServerAndPort("SFTP", rawHost, rawPort)
            }

            if (credentials == null) {
                Timber.w("No SFTP credentials found for host: ${forLog(host)}:$port")
                return null
            }

            SftpConnectionInfo(
                host = host,
                port = port,
                rawHost = rawHost,
                rawPort = rawPort,
                username = credentials.username,
                password = credentials.password,
                privateKey = credentials.decryptedSshPrivateKey,
                remotePath = remotePath
            )
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Error parsing SFTP path: $path")
            null
        }
    }

    /**
     * Bounds a blocking SFTP listing with a force-close watchdog. A bare withTimeout cannot
     * interrupt the blocking JSch ls; only closing the socket unblocks it. On expiry the watchdog
     * force-closes the pool (sftpClient.disconnectAll), which makes the parked ls return - either by
     * throwing or, via SftpConnectionPool.withConnection's outer catch, as a Result.failure. Both
     * shapes are converted to [ScanTimeoutException] so the failure reaches the UI as one message.
     */
    private suspend fun listWithWatchdog(
        resourceName: String,
        op: suspend () -> Result<List<SftpFileListing>>
    ): Result<List<SftpFileListing>> = coroutineScope {
        // Written by the watchdog coroutine, read by the listing coroutine on another IO thread.
        val timedOutFlag = AtomicBoolean(false)
        val watchdog = launch {
            delay(SCAN_WATCHDOG_TIMEOUT_MS)
            timedOutFlag.set(true)
            Timber.w(
                "SFTP scan watchdog fired after ${SCAN_WATCHDOG_TIMEOUT_MS}ms - forcing pool close for $resourceName"
            )
            runCatching { sftpClient.disconnectAll() }.onFailure { it.rethrowIfCancellation() }
        }
        try {
            val result = op()
            if (timedOutFlag.get()) throw ScanTimeoutException(resourceName, result.exceptionOrNull())
            result
        } catch (e: ScanTimeoutException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (timedOutFlag.get()) throw ScanTimeoutException(resourceName, e) else throw e
        } finally {
            watchdog.cancel()
        }
    }

    private suspend fun listWithEndpointFallback(
        initialInfo: SftpConnectionInfo,
        initialClientInfo: SftpClient.SftpConnectionInfo,
        list: suspend (SftpConnectionInfo, SftpClient.SftpConnectionInfo) -> Result<List<SftpFileListing>>,
    ): ListingAttempt {
        val firstResult = list(initialInfo, initialClientInfo)
        val failure = firstResult.exceptionOrNull()
        return if (failure == null || !isRetryableEndpointFailure(failure)) {
            ListingAttempt(initialInfo, initialClientInfo, firstResult)
        } else {
            val failed = HostPort(initialInfo.host, initialInfo.port)
            val fallback = endpointResolver.resolveAfterFailure(initialInfo.rawHost, initialInfo.rawPort, failed)
            if (fallback == null || fallback == failed) {
                val annotated = endpointResolver.annotateFailure(initialInfo.host, initialInfo.port, failure)
                val finalResult = if (annotated === failure) firstResult else Result.failure(annotated)
                ListingAttempt(initialInfo, initialClientInfo, finalResult)
            } else {
                val retryInfo = initialInfo.copy(host = fallback.host, port = fallback.port)
                val retryClientInfo = initialClientInfo.copy(host = fallback.host, port = fallback.port)
                ListingAttempt(retryInfo, retryClientInfo, list(retryInfo, retryClientInfo))
            }
        }
    }

    private companion object {
        // Above the 30 s JSch SO_TIMEOUT and the ~30 s keep-alive window so cleaner library-level
        // recoveries get first crack; this watchdog is the last-resort backstop guaranteeing the
        // scan terminates in any scenario.
        private const val SCAN_WATCHDOG_TIMEOUT_MS = 60_000L
        const val PAGE_REUSE_MAX_AGE_MS = 5L * 60L * 1000L
        const val COUNT_REUSE_MAX_AGE_MS = 30L * 1000L
        const val COUNT_LIMIT = 1000
        val UNBOUNDED_SIZE = SizeFilter(
            imageSizeMin = 0L,
            imageSizeMax = Long.MAX_VALUE,
            videoSizeMin = 0L,
            videoSizeMax = Long.MAX_VALUE,
            audioSizeMin = 0L,
            audioSizeMax = Long.MAX_VALUE
        )
    }
}

private const val ALL_FILES_TYPE_COUNT = 7

private data class DirectoryMappingResult(
    val items: List<MediaFile>,
    val regularFileCount: Int,
    val sizeRejectedCount: Int,
)

private fun mapSftpDirectoryListings(
    listings: List<SftpFileListing>,
    connectionInfo: SftpConnectionInfo,
    supportedTypes: Set<MediaType>,
    sizeFilter: SizeFilter?,
    showHiddenFiles: Boolean,
): DirectoryMappingResult {
    val isAllFilesMode = supportedTypes.size >= ALL_FILES_TYPE_COUNT
    var regularFileCount = 0
    var sizeRejectedCount = 0
    val items = listings.mapNotNull { listing ->
        val fileName = listing.path.substringAfterLast('/')
        if (!showHiddenFiles && fileName.startsWith(".")) {
            return@mapNotNull null
        }
        val fullPath = "sftp://${connectionInfo.host}:${connectionInfo.port}${listing.path}"
        if (listing.isDirectory) {
            if (TrashFolderContract.matchesTrashSegment(fileName)) {
                null
            } else {
                val safeFields = MediaFileIntegrity.sanitize(fileName, fullPath, MediaType.IMAGE, fullPath)
                MediaFile(
                    name = safeFields.name,
                    path = safeFields.path,
                    size = 0L,
                    createdDate = listing.modifiedDate,
                    type = safeFields.type,
                    isDirectory = true,
                    childCount = null,
                    metadataState = safeFields.metadataState
                )
            }
        } else {
            val mediaType = MediaTypeUtils.getMediaTypeForAllFiles(fileName, isAllFilesMode)
            if (mediaType != null && supportedTypes.contains(mediaType)) {
                if (sizeFilter == null || MediaTypeUtils.isFileSizeInRange(listing.size, mediaType, sizeFilter)) {
                    regularFileCount++
                    val safeFields = MediaFileIntegrity.sanitize(fileName, fullPath, mediaType, fullPath)
                    MediaFile(
                        name = safeFields.name,
                        path = safeFields.path,
                        size = listing.size,
                        createdDate = listing.modifiedDate,
                        type = safeFields.type,
                        isDirectory = false,
                        metadataState = safeFields.metadataState
                    )
                } else {
                    sizeRejectedCount++
                    null
                }
            } else {
                null
            }
        }
    }.sortedWith(
        compareBy<MediaFile> { !it.isDirectory }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    )
    return DirectoryMappingResult(items, regularFileCount, sizeRejectedCount)
}

@Suppress("TooGenericExceptionCaught")
private suspend fun countSftpDirectoryChildren(
    path: String,
    credentialsId: String?,
    showHiddenFiles: Boolean,
    parsePath: suspend (String, String?) -> SftpConnectionInfo?,
    withFallback: suspend (
        SftpConnectionInfo,
        SftpClient.SftpConnectionInfo,
        suspend (SftpConnectionInfo, SftpClient.SftpConnectionInfo) -> Result<List<SftpFileListing>>
    ) -> ListingAttempt,
    list: suspend (SftpConnectionInfo, SftpClient.SftpConnectionInfo) -> Result<List<SftpFileListing>>,
): Int? = try {
    val initialConnectionInfo = parsePath(path, credentialsId)
    if (initialConnectionInfo == null) {
        null
    } else {
        val initialClientInfo = SftpClient.SftpConnectionInfo(
            host = initialConnectionInfo.host,
            port = initialConnectionInfo.port,
            username = initialConnectionInfo.username,
            password = initialConnectionInfo.password,
            privateKey = initialConnectionInfo.privateKey,
            passphrase = initialConnectionInfo.password.ifEmpty { null }
        )
        val attempt = withFallback(initialConnectionInfo, initialClientInfo) { info, client ->
            val key = "sftp://${info.host}:${info.port}"
            ConnectionThrottleManager.withThrottle(
                protocol = ConnectionThrottleManager.ProtocolLimits.SFTP,
                resourceKey = key,
                highPriority = false
            ) {
                list(info, client)
            }
        }
        if (attempt.result.isFailure) {
            Timber.w(
                "SFTP countDirectoryChildren failed for %s: %s",
                path,
                attempt.result.exceptionOrNull()?.message
            )
            null
        } else {
            attempt.result.getOrNull()?.count { child ->
                val childName = child.path.substringAfterLast('/')
                (showHiddenFiles || !childName.startsWith(".")) &&
                    !TrashFolderContract.matchesTrashSegment(childName)
            }
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Timber.w(e, "SFTP countDirectoryChildren error for %s", path)
    null
}

private fun isRetryableEndpointFailure(failure: Throwable): Boolean {
    val classified = NetworkErrorClassifier.classifySilently(failure)
    return classified is NetworkTimeoutException ||
        (classified is NetworkConnectionLostException && classified !is WifiRequiredException)
}

private data class ListingAttempt(
    val connectionInfo: SftpConnectionInfo,
    val clientInfo: SftpClient.SftpConnectionInfo,
    val result: Result<List<SftpFileListing>>,
)

private data class SftpConnectionInfo(
    val host: String,
    val port: Int,
    val rawHost: String,
    val rawPort: Int,
    val username: String,
    val password: String,
    val privateKey: String?,
    val remotePath: String
)
