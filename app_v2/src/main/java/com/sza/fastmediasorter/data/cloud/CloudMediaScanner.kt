package com.sza.fastmediasorter.data.cloud

import android.content.Context
import com.sza.fastmediasorter.data.common.MediaTypeUtils
import com.sza.fastmediasorter.data.network.ConnectionThrottleManager
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.MediaFilePage
import com.sza.fastmediasorter.domain.usecase.MediaScanner
import com.sza.fastmediasorter.domain.usecase.ScanProgressCallback
import com.sza.fastmediasorter.domain.usecase.SizeFilter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CloudMediaScanner @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val accountClients: CloudAccountClients,
    private val resourceRepository: ResourceRepository,
    private val cloudPathParser: CloudPathParser,
    private val ownerResolver: CloudOwnerAccountResolver
) : MediaScanner {

    private val listingCache = CloudListingPageCache()

    override suspend fun scanFolder(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean,
        onProgress: com.sza.fastmediasorter.domain.usecase.ScanProgressCallback?
    ): List<MediaFile> {
        return scanFolderInternal(
            path,
            supportedTypes,
            sizeFilter,
            credentialsId,
            scanSubdirectories,
            showHiddenFiles,
            onProgress,
            includeDirectories = false
        )
    }

    // Size and parameter count predate FMSAND-5674; the account lookup it added already lives in findResource.
    @Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private suspend fun scanFolderInternal(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean,
        @Suppress("UNUSED_PARAMETER") onProgress: com.sza.fastmediasorter.domain.usecase.ScanProgressCallback?,
        includeDirectories: Boolean
    ): List<MediaFile> = withContext(Dispatchers.IO) {
        try {
            // S0236: normalize the incoming path so legacy single-slash form (cloud:/<provider>/<id>),
            // produced by older builds and still stored in some resources.path rows, is treated
            // identically to the canonical double-slash form. Without this, the legacy form falls
            // into the `else` branch below, the entire path becomes the folderId, and the resource
            // lookup never matches → empty browse screen.
            val schemeNormalized = cloudPathParser.normalizePath(path)

            // FMSAND-5674: an account-form path names its account; resource paths hold the account-less
            // form, so the account is cut off for matching and used to tell apart two resources of
            // different accounts that share a path.
            val parsedLocation = CloudLocations.parse(schemeNormalized)
            val pathAccount = parsedLocation?.accountKey
            val normalizedPath = if (pathAccount != null) {
                CloudLocations.stripAccount(schemeNormalized)
            } else {
                schemeNormalized
            }
            val wantedAccount = pathAccount ?: credentialsId?.takeIf { it.isNotBlank() }

            // For cloud resources, path can be either:
            // 1. Full path like "cloud://google_drive/FOLDER_ID"
            // 2. Just the FOLDER_ID (for backward compatibility)
            val folderId = when {
                parsedLocation != null -> folderIdFromLocation(parsedLocation)
                normalizedPath.startsWith("cloud://") -> normalizedPath.substringAfterLast("/")
                else -> normalizedPath
            }

            val resolved = resolveTarget(path, normalizedPath, folderId, parsedLocation, wantedAccount)
                ?: return@withContext emptyList()
            val (cloudProvider, accountKey, actualFolderId) = resolved

            // The account of the resource (credentialsId: e-mail, or the account id for Dropbox).
            val client = acquireClient(cloudProvider, accountKey)

            Timber.d("CloudMediaScanner: Scanning folder actualFolderId=$actualFolderId")

            // Scan folder (throttled to avoid network overload)
            // The account is part of the key, so two accounts of one provider do not share a semaphore.
            val resourceKey = "cloud://" +
                CloudLocations.authorityOf(cloudProvider.name, accountKey) + "/$actualFolderId"

            val allCloudFiles = if (scanSubdirectories) {
                // Recursive scan: collect files from all subfolders
                listFilesRecursive(client, actualFolderId, resourceKey)
            } else {
                // Single level scan across all provider pages
                listAllPages(client, actualFolderId, resourceKey)
            }

            // Filter and convert to MediaFile
            // When all 7 media types are supported (allFiles mode), treat unknown files as TEXT
            val isAllFilesMode = supportedTypes.size >= 7
            // FMSAND-5674: every location carries the account of its resource, so an operation, a
            // thumbnail or a playback started from it runs in that account.
            val authority = CloudLocations.authorityOf(cloudProvider.name.lowercase(), accountKey)

            allCloudFiles.mapNotNull { cloudFile ->
                if (cloudFile.isFolder) {
                    if (includeDirectories) {
                        // Add subdirectory to results
                        MediaFile(
                            name = cloudFile.name,
                            path = "cloud://$authority/${cloudFile.id}",
                            type = MediaType.IMAGE, // Placeholder type for folders
                            size = 0L,
                            createdDate = cloudFile.modifiedDate,
                            isDirectory = true,
                            childCount = 0, // Expensive to calculate for Cloud, setting to 0
                            cloudDisplayPath = cloudFile.path,
                            cloudItemId = cloudFile.id
                        )
                    } else {
                        null
                    }
                } else {
                    // Skip hidden files if not requested (files starting with ".")
                    if (!showHiddenFiles && cloudFile.name.startsWith(".")) {
                        return@mapNotNull null
                    }
                    // CLOUD-SOURCES 0.1 rule 3: never list or classify non-binary Google Workspace docs.
                    if (GoogleDriveRestClientUtils.isVirtualWorkspaceDocument(cloudFile.mimeType)) {
                        return@mapNotNull null
                    }

                    val mediaType = if (MediaTypeUtils.isBrowsingJunk(cloudFile.name)) {
                        null
                    } else {
                        MediaTypeUtils.getMediaTypeFromMime(cloudFile.mimeType)
                            ?: MediaTypeUtils.getMediaTypeForAllFiles(cloudFile.name, isAllFilesMode)
                    }

                    if (mediaType != null && supportedTypes.contains(mediaType)) {
                        if (sizeFilter != null && !MediaTypeUtils.isFileSizeInRange(cloudFile.size, mediaType, sizeFilter)) {
                            return@mapNotNull null
                        }

                        MediaFile(
                            name = cloudFile.name,
                            path = "cloud://$authority/${cloudFile.id}",
                            type = mediaType,
                            size = cloudFile.size,
                            createdDate = cloudFile.modifiedDate,
                            thumbnailUrl = cloudFile.thumbnailUrl,
                            webViewUrl = cloudFile.webViewUrl,
                            cloudDisplayPath = cloudFile.path,
                            cloudItemId = cloudFile.id
                        )
                    } else {
                        null
                    }
                }
            }.sortedWith(
                // Sort: folders first, then by name
                compareBy<MediaFile> { !it.isDirectory }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            )
        } catch (e: CancellationException) {
            // First arm on purpose: CancellationException extends IllegalStateException, so the
            // authentication arm below takes every cancellation and reports normal teardown as a
            // failed scan - and hands back an empty folder as if it were the answer (S1889).
            throw e
        } catch (e: IllegalStateException) {
            // Re-throw authentication errors to be handled by ViewModel
            if (e.message?.contains("Interactive sign-in required", ignoreCase = true) == true ||
                e.message?.contains("Not authenticated", ignoreCase = true) == true ||
                e.message?.contains("Authentication cancelled", ignoreCase = true) == true
            ) {
                throw e
            } else {
                Timber.e(e, "Error scanning cloud folder")
                emptyList()
            }
        } catch (e: Exception) {
            Timber.e(e, "Error scanning cloud folder")
            emptyList()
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
        try {
            // Callers pass the resource location, never a resource id; scanFolderInternal resolves the
            // resource and its account's client. Resource paths are account-less, so the key binds the
            // account: two accounts holding the same folder path must not share a cached listing.
            val listingKey = CloudListingPageCache.Key(
                CloudLocations.withAccount(path, CloudLocations.accountOf(path) ?: credentialsId),
                supportedTypes,
                sizeFilter,
                scanSubdirectories,
                showHiddenFiles
            )
            val allFiles = listingCache.getOrLoad(listingKey, reuseMaxAgeMs) {
                scanFolderInternal(
                    path,
                    supportedTypes,
                    sizeFilter,
                    credentialsId,
                    scanSubdirectories,
                    showHiddenFiles,
                    null,
                    includeDirectories = false
                )
            }

            val start = offset.coerceAtMost(allFiles.size)
            val end = (offset + limit).coerceAtMost(allFiles.size)
            val pageFiles = if (start < end) allFiles.subList(start, end).toList() else emptyList()
            val hasMore = end < allFiles.size

            MediaFilePage(pageFiles, hasMore)
        } catch (e: CancellationException) {
            // First arm on purpose: CancellationException extends IllegalStateException, so the
            // authentication arm below takes every cancellation and reports normal teardown as a
            // failed scan - and hands back an empty folder as if it were the answer (S1889).
            throw e
        } catch (e: IllegalStateException) {
            // Re-throw authentication errors to be handled by ViewModel
            if (e.message?.contains("Interactive sign-in required", ignoreCase = true) == true ||
                e.message?.contains("Not authenticated", ignoreCase = true) == true ||
                e.message?.contains("Authentication cancelled", ignoreCase = true) == true
            ) {
                throw e
            } else {
                Timber.e(e, "Error scanning cloud folder paged")
                MediaFilePage(emptyList(), false)
            }
        } catch (e: Exception) {
            Timber.e(e, "Error scanning cloud folder paged")
            MediaFilePage(emptyList(), false)
        }
    }

    override suspend fun getFileCount(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean
    ): Int {
        // A count asked right beside a listing of the same folder is answered from that listing.
        val page = scanPage(
            path, supportedTypes, sizeFilter, offset = 0, limit = COUNT_LIMIT, credentialsId,
            scanSubdirectories, showHiddenFiles, reuseMaxAgeMs = COUNT_REUSE_MAX_AGE_MS
        )
        // If we got exactly 1000 files, there are likely more (return 1000 to show ">1000")
        // If we got less, that's the actual count
        return page.files.size
    }

    override suspend fun listDirectoryContents(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        showHiddenFiles: Boolean
    ): List<MediaFile> {
        // Cloud storage: use scanFolderInternal with includeDirectories=true
        return scanFolderInternal(
            path = path,
            supportedTypes = supportedTypes,
            sizeFilter = sizeFilter,
            credentialsId = credentialsId,
            scanSubdirectories = false, // Only immediate children
            showHiddenFiles = showHiddenFiles,
            onProgress = null,
            includeDirectories = true
        )
    }

    override suspend fun isWritable(path: String, credentialsId: String?): Boolean {
        // Cloud storage is always writable if authenticated
        return true
    }

    /**
     * Resolve (provider, accountKey, folderId) for either a stored resource root or a subfolder
     * below it. Subfolders use [parsedLocation] and resolve their account from the URI, the caller's
     * credentialsId, or [ownerResolver].
     */
    private suspend fun resolveTarget(
        path: String,
        normalizedPath: String,
        folderId: String,
        parsedLocation: CloudLocation?,
        wantedAccount: String?
    ): Triple<CloudProvider, String?, String>? {
        val resource = findResource(path, normalizedPath, folderId, parsedLocation?.provider, wantedAccount)
        return when {
            resource != null -> {
                Timber.d(
                    "CloudMediaScanner: Found resource id=${resource.id}, name=${resource.name}, " +
                        "cloudFolderId=${resource.cloudFolderId}"
                )
                resource.cloudProvider?.let { provider ->
                    Triple(provider, resource.credentialsId, resource.cloudFolderId ?: folderId)
                }
            }
            parsedLocation == null -> {
                Timber.w("CloudMediaScanner: No resource found for path=$normalizedPath, folderId=$folderId")
                null
            }
            else -> {
                val accountKey = wantedAccount ?: resolveSubfolderAccount(parsedLocation)
                Timber.d(
                    "CloudMediaScanner: Resolved subfolder provider=${parsedLocation.provider}, " +
                        "named=${accountKey != null}, folderId=$folderId"
                )
                Triple(parsedLocation.provider, accountKey, folderId)
            }
        }
    }

    private suspend fun resolveSubfolderAccount(location: CloudLocation): String? =
        when (val owner = ownerResolver.accountFor(location.provider, location.rest)) {
            is OwnerAccount.Account -> owner.key
            OwnerAccount.None -> null
            OwnerAccount.Ambiguous -> {
                Timber.w("CloudMediaScanner: ambiguous account for ${location.provider} subfolder")
                error("Not authenticated with ${location.provider}. Sign in to the account of this resource.")
            }
        }

    private fun folderIdFromLocation(location: CloudLocation): String = when (location.provider) {
        CloudProvider.DROPBOX -> location.rest.trim('/').let { if (it.isEmpty()) "" else "/$it" }
        CloudProvider.GOOGLE_DRIVE, CloudProvider.ONEDRIVE -> location.rest.trim('/').ifEmpty { ROOT_FOLDER_ID }
    }

    /**
     * Find resource - use path matching for full cloud paths, or cloudFolderId for legacy. Only the
     * resources of [provider] and [wantedAccount] are candidates (all of them when null), so two
     * accounts or providers that hold the same folder path each find their own resource.
     */
    private suspend fun findResource(
        path: String,
        normalizedPath: String,
        folderId: String,
        provider: CloudProvider?,
        wantedAccount: String?
    ): MediaResource? {
        val resources = resourceRepository.getAllResourcesSync().filter { candidate ->
            (provider == null || candidate.cloudProvider == provider) &&
                (wantedAccount == null || candidate.credentialsId.equals(wantedAccount, ignoreCase = true))
        }
        val isFullCloudPath = normalizedPath.startsWith("cloud://")
        val alternateFolderId = if (folderId.startsWith("/")) folderId.removePrefix("/") else "/$folderId"
        return if (isFullCloudPath) {
            // Match by path first (handles Dropbox /path vs path mismatch).
            // Also try the original (un-normalized) path so resources stored with the legacy
            // cloud:/ format still match before the Room migration runs.
            resources.find { it.path == normalizedPath }
                ?: resources.find { it.path == path }
                ?: resources.find { it.cloudFolderId == folderId }
                ?: resources.find { it.cloudFolderId == alternateFolderId }
        } else {
            resources.find { it.cloudFolderId == folderId }
        }
    }

    /**
     * The client of the resource's account, with a live session. FMSAND-5674: it replaces the old
     * per-provider restore that fell back to the client's own sign-in call, which returned whichever
     * account was live and let a scan proceed in the wrong one. The same client serves every page of one scan,
     * so a second scan switching the provider's session cannot move this one to another account.
     *
     * The "Not authenticated with" prefix is how the catch block of the scan re-throws to the ViewModel.
     */
    private suspend fun acquireClient(provider: CloudProvider, credentialsId: String?): CloudStorageClient {
        Timber.d("FMSAND-5674: scan acquire provider=$provider named=${credentialsId != null}")
        return when (val acquired = accountClients.acquire(provider, credentialsId)) {
            is CloudAccountClient.Ready -> acquired.client
            is CloudAccountClient.AuthRequired -> {
                Timber.w("CloudMediaScanner: account of the resource has no session ($provider)")
                error("Not authenticated with $provider. Sign in to the account of this resource.")
            }
        }
    }

    /**
     * Recursively list all files in folder and all subfolders across all pages.
     */
    private suspend fun listFilesRecursive(
        client: CloudStorageClient,
        folderId: String,
        resourceKey: String
    ): List<CloudFile> {
        val allFiles = mutableListOf<CloudFile>()
        val cloudFiles = listAllPages(client, folderId, resourceKey)
        cloudFiles.forEach { cloudFile ->
            if (cloudFile.isFolder) {
                val subfolderFiles = listFilesRecursive(client, cloudFile.id, resourceKey)
                allFiles.addAll(subfolderFiles)
            } else {
                allFiles.add(cloudFile)
            }
        }
        return allFiles
    }

    private suspend fun listAllPages(
        client: CloudStorageClient,
        folderId: String,
        resourceKey: String
    ): List<CloudFile> {
        val allFiles = mutableListOf<CloudFile>()
        var pageToken: String? = null
        var pageCount = 0
        do {
            currentCoroutineContext().ensureActive()
            val currentToken = pageToken
            val result = ConnectionThrottleManager.withThrottle(
                protocol = ConnectionThrottleManager.ProtocolLimits.CLOUD,
                resourceKey = resourceKey,
                highPriority = false,
                operation = { client.listFiles(folderId, currentToken) }
            )
            when (result) {
                is CloudResult.Success -> {
                    allFiles.addAll(result.data.first)
                    pageToken = result.data.second
                }
                is CloudResult.Error -> {
                    Timber.e("CloudMediaScanner: listFiles failed in $folderId - ${result.message}")
                    if (isAuthFailure(result.message)) {
                        error("Not authenticated: ${result.message}")
                    }
                    pageToken = null
                }
            }
            pageCount++
        } while (pageToken != null && pageCount < MAX_LIST_PAGES)
        return allFiles
    }

    private fun isAuthFailure(message: String): Boolean =
        AUTH_ERROR_MARKERS.any { marker -> message.contains(marker, ignoreCase = true) }

    private companion object {
        const val ROOT_FOLDER_ID = "root"
        const val PAGE_REUSE_MAX_AGE_MS = 5L * 60L * 1000L
        const val COUNT_REUSE_MAX_AGE_MS = 30L * 1000L
        const val COUNT_LIMIT = 1000
        const val MAX_LIST_PAGES = 100
        val AUTH_ERROR_MARKERS = listOf(
            "not authenticated",
            "authentication required",
            "sign-in required",
            "re-auth",
            "unauthorized",
            "401"
        )
    }
}
