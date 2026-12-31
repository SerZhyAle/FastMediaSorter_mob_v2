package com.sza.fastmediasorter.domain.usecase.search

import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.search.SkippedSearchSource
import com.sza.fastmediasorter.domain.model.search.SkippedSourceReason
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchFilter
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchOutcome
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchQueryMatcher
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchResultItem
import com.sza.fastmediasorter.domain.repository.FavoritesRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.MediaScannerFactory
import com.sza.fastmediasorter.util.VirtualPathUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

/**
 * Executes a cross-source search over every configured local and cached remote/cloud source.
 * Local folders answer immediately; network and cloud sources read their saved cache snapshots
 * first without opening live network connections; PIN-locked, disabled, and offline sources are
 * skipped and reported in [UnifiedSearchOutcome.skippedSources] without leaking locked file names.
 */
class ExecuteUnifiedSearchUseCase @Inject constructor(
    private val resourceRepository: ResourceRepository,
    private val favoritesRepository: FavoritesRepository,
    private val settingsRepository: SettingsRepository,
    private val cachedFileListRepository: CachedFileListRepository,
    private val mediaScannerFactory: MediaScannerFactory,
    private val remoteSourceAvailabilityGate: RemoteSourceAvailabilityGate,
    private val mediaCapabilities: MediaCapabilities,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    suspend operator fun invoke(
        filter: UnifiedSearchFilter,
        nowMs: Long = System.currentTimeMillis(),
    ): UnifiedSearchOutcome = withContext(ioDispatcher) {
        if (filter.isEmpty()) {
            UnifiedSearchOutcome(
                results = emptyList(),
                searchedSourceNames = emptyList(),
                skippedSources = emptyList(),
                usedCachedRemote = false,
                hasRefreshableRemoteSources = false,
            )
        } else {
            executeSearch(filter, nowMs)
        }
    }

    private suspend fun executeSearch(
        filter: UnifiedSearchFilter,
        nowMs: Long,
    ): UnifiedSearchOutcome {
        val settings = settingsRepository.getSettings().first()
        val resources = resourceRepository.getAllResourcesSync()
            .filter { !it.isHidden && isSearchableType(it.type) }
        val favoritePaths = favoritesRepository.getFileFavoritesSync()
            .mapTo(HashSet()) { it.uri }

        val results = mutableListOf<UnifiedSearchResultItem>()
        val searchedNames = mutableListOf<String>()
        val skipped = mutableListOf<SkippedSearchSource>()
        var usedCachedRemote = false
        var hasRefreshableRemote = false

        for (resource in resources) {
            val skipReason = classifySkipReason(resource)
            if (skipReason != null) {
                skipped.add(SkippedSearchSource(resource.id, resource.name, skipReason))
                // The refresh button is the way to retry an offline share, so it stays for one.
                hasRefreshableRemote = hasRefreshableRemote || isRetryableOnline(resource, skipReason)
                continue
            }
            if (resource.type == ResourceType.LOCAL) {
                val scanned = scanLocalResource(resource, settings)
                if (scanned == null) {
                    skipped.add(SkippedSearchSource(resource.id, resource.name, SkippedSourceReason.OFFLINE))
                } else {
                    searchedNames.add(resource.name)
                    collectMatches(scanned, resource, settings, favoritePaths, filter, nowMs, false, results)
                }
            } else {
                hasRefreshableRemote = true
                val cached = cachedFileListRepository.getCachedFiles(resource.id)
                if (cached != null) {
                    usedCachedRemote = true
                    searchedNames.add(resource.name)
                    collectMatches(cached, resource, settings, favoritePaths, filter, nowMs, true, results)
                }
            }
        }

        val sorted = dedupeLocalHits(results).sortedWith(
            compareByDescending<UnifiedSearchResultItem> {
                UnifiedSearchQueryMatcher.effectiveTimestamp(it.file)
            }.thenBy { it.file.name.lowercase() }
        )
        return UnifiedSearchOutcome(
            results = sorted,
            searchedSourceNames = searchedNames,
            skippedSources = skipped,
            usedCachedRemote = usedCachedRemote,
            hasRefreshableRemoteSources = hasRefreshableRemote,
        )
    }

    /**
     * Resources overlap (a folder, its parent, virtual collections), so one local file matches once per
     * resource covering it. Keeps one hit per physical file, owned by the deepest real folder.
     */
    private fun dedupeLocalHits(hits: List<UnifiedSearchResultItem>): List<UnifiedSearchResultItem> {
        // The sort is stable, so equally specific owners keep the user's resource order.
        val byOwner = hits.sortedByDescending(::ownerSpecificity)
        val keptIndexByKey = HashMap<String, Int>()
        val kept = mutableListOf<UnifiedSearchResultItem>()
        for (hit in byOwner) {
            val keys = physicalFileKeys(hit)
            val existing = keys.firstNotNullOfOrNull { keptIndexByKey[it] }
            val index = existing ?: kept.size
            keys.forEach { keptIndexByKey[it] = index }
            if (existing == null) {
                kept.add(hit)
            } else if (hit.isFavorite) {
                val owner = kept[index]
                kept[index] = owner.copy(file = owner.file.copy(isFavorite = true), isFavorite = true)
            }
        }
        return kept
    }

    private fun ownerSpecificity(hit: UnifiedSearchResultItem): Int =
        if (VirtualPathUtils.isVirtualPath(hit.sourceRootPath)) 0 else hit.sourceRootPath.trimEnd('/').length

    /** A local file is named by its path and, for MediaStore rows, its id; either one matching is the same file. */
    private fun physicalFileKeys(hit: UnifiedSearchResultItem): List<String> {
        if (hit.resourceType != ResourceType.LOCAL) return listOf("${hit.resourceId}:${hit.file.path}")
        val mediaStoreId = hit.file.contentUri
            ?.takeIf { it.startsWith(MEDIA_STORE_URI_PREFIX) }
            ?.substringAfterLast('/')
            ?.toLongOrNull()
        return listOfNotNull(canonicalLocalPath(hit.file.path), mediaStoreId?.let { "media:$it" })
    }

    private fun canonicalLocalPath(path: String): String {
        if (!path.startsWith('/')) return path
        return try {
            File(path).canonicalPath
        } catch (exception: IOException) {
            Timber.w(exception, "UnifiedSearch: cannot canonicalize a result path")
            path
        }
    }

    private fun isSearchableType(type: ResourceType): Boolean =
        type == ResourceType.LOCAL || type.isNetworkResource

    private fun classifySkipReason(resource: MediaResource): SkippedSourceReason? = when {
        resource.isPinProtected -> SkippedSourceReason.PIN_LOCKED
        !remoteSourceAvailabilityGate.isEnabled(resource) -> SkippedSourceReason.DISABLED
        !resource.isAvailable || resource.needsSignIn -> SkippedSourceReason.OFFLINE
        else -> null
    }

    private fun isRetryableOnline(resource: MediaResource, reason: SkippedSourceReason): Boolean =
        reason == SkippedSourceReason.OFFLINE &&
            resource.type != ResourceType.LOCAL &&
            !resource.needsSignIn

    private suspend fun scanLocalResource(
        resource: MediaResource,
        settings: AppSettings,
    ): List<MediaFile>? {
        val scanner = mediaScannerFactory.getScanner(ResourceType.LOCAL)
        val allowHidden = isHiddenAllowed(resource, settings)
        val types = effectiveSupportedTypes(resource)
        return try {
            scanner.scanFolder(
                path = resource.path,
                supportedTypes = types,
                sizeFilter = null,
                credentialsId = resource.credentialsId,
                scanSubdirectories = resource.scanSubdirectories,
                showHiddenFiles = allowHidden,
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: SecurityException) {
            Timber.w(exception, "UnifiedSearch: local permission denied for resource %d", resource.id)
            null
        } catch (exception: IllegalStateException) {
            Timber.w(exception, "UnifiedSearch: local scan state error for resource %d", resource.id)
            null
        } catch (exception: java.io.IOException) {
            Timber.w(exception, "UnifiedSearch: local IO error for resource %d", resource.id)
            null
        }
    }

    @Suppress("LongParameterList")
    private fun collectMatches(
        files: List<MediaFile>,
        resource: MediaResource,
        settings: AppSettings,
        favoritePaths: Set<String>,
        filter: UnifiedSearchFilter,
        nowMs: Long,
        fromCache: Boolean,
        out: MutableList<UnifiedSearchResultItem>,
    ) {
        val allowHidden = isHiddenAllowed(resource, settings)
        for (file in files) {
            if (!allowHidden && UnifiedSearchQueryMatcher.isHiddenFile(file)) continue
            val isFav = file.isFavorite || file.path in favoritePaths ||
                (file.contentUri != null && file.contentUri in favoritePaths)
            if (UnifiedSearchQueryMatcher.matches(file, isFav, filter, nowMs)) {
                val location = UnifiedSearchQueryMatcher.deriveParentAndSubfolder(
                    sourceRootPath = resource.path,
                    filePath = file.path,
                    cloudDisplayPath = file.cloudDisplayPath,
                )
                out.add(
                    UnifiedSearchResultItem(
                        file = file.copy(resourceId = resource.id, isFavorite = isFav),
                        resourceId = resource.id,
                        resourceName = resource.name,
                        resourceType = resource.type,
                        sourceRootPath = resource.path,
                        subfolderDisplay = location.subfolderDisplay,
                        parentFolderPath = location.parentFolderPath,
                        isFavorite = isFav,
                        fromCache = fromCache,
                    )
                )
            }
        }
    }

    private fun isHiddenAllowed(resource: MediaResource, settings: AppSettings): Boolean =
        settings.allFiles && settings.showHiddenFiles && resource.showHiddenFiles

    private fun effectiveSupportedTypes(resource: MediaResource): Set<MediaType> {
        val requested = if (resource.allFiles) MediaType.entries.toSet() else resource.supportedMediaTypes
        return requested.filterTo(HashSet()) { type ->
            when (type) {
                MediaType.IMAGE, MediaType.GIF -> mediaCapabilities.supportsImages
                MediaType.VIDEO -> mediaCapabilities.supportsVideo
                MediaType.AUDIO -> mediaCapabilities.supportsAudio
                MediaType.TEXT,
                MediaType.PDF,
                MediaType.OFFICE_DOCUMENT,
                -> mediaCapabilities.supportsDocuments
                MediaType.EPUB -> mediaCapabilities.supportsEpub
                MediaType.BINARY_ARCHIVE,
                MediaType.BINARY_DISK,
                MediaType.BINARY_EXECUTABLE,
                MediaType.BINARY_OTHER,
                -> true
            }
        }
    }

    private companion object {
        const val MEDIA_STORE_URI_PREFIX = "content://media/"
    }
}
