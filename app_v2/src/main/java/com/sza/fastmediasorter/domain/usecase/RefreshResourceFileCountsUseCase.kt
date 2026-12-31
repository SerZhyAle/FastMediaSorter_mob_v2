package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.util.VirtualPathUtils
import kotlinx.coroutines.flow.first
import timber.log.Timber
import javax.inject.Inject

class RefreshResourceFileCountsUseCase @Inject constructor(
    private val resourceRepository: ResourceRepository,
    private val settingsRepository: SettingsRepository,
    private val mediaScannerFactory: MediaScannerFactory,
    private val resolveScanFilter: ResolveScanFilterUseCase,
) {
    @Suppress("TooGenericExceptionCaught")
    suspend operator fun invoke(resourceIds: Collection<Long>) {
        val uniqueIds = resourceIds.distinct()
        val settings = if (uniqueIds.isNotEmpty()) loadSettingsOrNull() else null
        if (settings != null) {
            val targetsById = resolveInitialTargets(uniqueIds)
            if (targetsById.isNotEmpty()) {
                val localPaths = targetsById.values
                    .filter { it.type == ResourceType.LOCAL && !VirtualPathUtils.isVirtualPath(it.path) }
                    .map { it.path }
                if (localPaths.isNotEmpty()) {
                    collectLocalAndVirtualDependents(localPaths).forEach { dependent ->
                        targetsById.putIfAbsent(dependent.id, dependent)
                    }
                }
                targetsById.values.forEach { resource -> refreshResource(resource, settings) }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun resolveInitialTargets(uniqueIds: List<Long>): LinkedHashMap<Long, MediaResource> {
        val targetsById = linkedMapOf<Long, MediaResource>()
        uniqueIds.forEach { resourceId ->
            runCatching { resourceRepository.getResourceById(resourceId) }
                .onFailure { e ->
                    e.rethrowIfCancellation()
                    Timber.w(e, "Resource lookup failed for id=%d", resourceId)
                }
                .getOrNull()
                ?.let { targetsById[it.id] = it }
        }
        return targetsById
    }

    /**
     * Refresh all non-PIN-protected virtual aggregates and any non-PIN-protected local resources
     * matching or containing [changedPaths] (or all non-PIN-protected local resources when empty).
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun refreshLocalAndVirtualCounts(changedPaths: Collection<String> = emptyList()) {
        val settings = loadSettingsOrNull() ?: return
        val targets = collectLocalAndVirtualDependents(changedPaths, includeAllLocalWhenEmpty = true)
        targets.forEach { resource -> refreshResource(resource, settings) }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun loadSettingsOrNull(): AppSettings? = try {
        settingsRepository.getSettings().first()
    } catch (e: Exception) {
        e.rethrowIfCancellation()
        Timber.w(e, "Resource count refresh skipped: settings unavailable")
        null
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun collectLocalAndVirtualDependents(
        changedPaths: Collection<String>,
        includeAllLocalWhenEmpty: Boolean = false
    ): List<MediaResource> {
        val allResources = try {
            resourceRepository.getAllResourcesSync()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Dependent resource scan skipped: resource list unavailable")
            return emptyList()
        }
        val normalizedChanged = changedPaths.mapNotNull { it.trimEnd('/').ifEmpty { null } }
        return allResources.filter { candidate ->
            when {
                candidate.isPinProtected -> false
                VirtualPathUtils.isVirtualPath(candidate.path) -> true
                candidate.type != ResourceType.LOCAL -> false
                normalizedChanged.isEmpty() -> includeAllLocalWhenEmpty
                else -> isMatchingOrAncestorLocal(candidate, normalizedChanged)
            }
        }
    }

    private fun isMatchingOrAncestorLocal(
        candidate: MediaResource,
        normalizedChangedPaths: List<String>
    ): Boolean {
        val candidatePath = candidate.path.trimEnd('/')
        if (candidatePath.isEmpty()) return false
        return normalizedChangedPaths.any { changedPath ->
            changedPath == candidatePath ||
                (candidate.scanSubdirectories && changedPath.startsWith("$candidatePath/"))
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun refreshResource(resource: MediaResource, settings: AppSettings) {
        try {
            val scanFilter = resolveScanFilter(resource, settings)
            val showHiddenFiles = settings.showHiddenFiles || resource.showHiddenFiles
            val scanner = mediaScannerFactory.getScanner(resource.type)
            // Match BrowseLoadingManager: subfolder mode lists root direct children (files + folders),
            // whereas flat/recursive mode counts files across the resource tree.
            val fileCount = if (resource.scanSubdirectories && resource.showSubfoldersAsItems) {
                scanner.listDirectoryContents(
                    path = resource.path,
                    supportedTypes = scanFilter.mediaTypes,
                    sizeFilter = scanFilter.sizeFilter,
                    credentialsId = resource.credentialsId,
                    showHiddenFiles = showHiddenFiles,
                ).size
            } else {
                scanner.getFileCount(
                    path = resource.path,
                    supportedTypes = scanFilter.mediaTypes,
                    sizeFilter = scanFilter.sizeFilter,
                    credentialsId = resource.credentialsId,
                    scanSubdirectories = resource.scanSubdirectories,
                    showHiddenFiles = showHiddenFiles,
                )
            }
            if (fileCount != resource.fileCount) {
                resourceRepository.updateFileCount(resource.id, fileCount)
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Resource count refresh failed for id=%d", resource.id)
        }
    }
}
