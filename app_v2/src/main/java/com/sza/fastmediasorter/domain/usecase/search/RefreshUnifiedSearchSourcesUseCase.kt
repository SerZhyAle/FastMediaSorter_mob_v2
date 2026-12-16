package com.sza.fastmediasorter.domain.usecase.search

import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.search.SkippedSearchSource
import com.sza.fastmediasorter.domain.model.search.SkippedSourceReason
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.GetMediaFilesUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * Explicitly refreshes reachable, enabled, non-PIN remote/cloud sources with bounded concurrency
 * and stores fresh snapshots in [CachedFileListRepository] so follow-up unified searches reflect
 * live server contents. Cancellable through standard coroutine cancellation.
 */
class RefreshUnifiedSearchSourcesUseCase @Inject constructor(
    private val resourceRepository: ResourceRepository,
    private val settingsRepository: SettingsRepository,
    private val getMediaFilesUseCase: GetMediaFilesUseCase,
    private val cachedFileListRepository: CachedFileListRepository,
    private val remoteSourceAvailabilityGate: RemoteSourceAvailabilityGate,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /** Summary of an explicit online remote-source refresh triggered from Unified Search. */
    data class RefreshRemoteSourcesResult(
        val refreshedCount: Int,
        val failedSources: List<SkippedSearchSource>,
    )

    suspend operator fun invoke(
        onProgress: ((completed: Int, total: Int, currentName: String) -> Unit)? = null,
    ): RefreshRemoteSourcesResult = withContext(ioDispatcher) {
        val settings = settingsRepository.getSettings().first()
        val targets = resourceRepository.getAllResourcesSync().filter { resource ->
            !resource.isHidden &&
                resource.type.isNetworkResource &&
                !resource.isPinProtected &&
                remoteSourceAvailabilityGate.isEnabled(resource) &&
                resource.isAvailable &&
                !resource.needsSignIn
        }
        if (targets.isEmpty()) {
            RefreshRemoteSourcesResult(refreshedCount = 0, failedSources = emptyList())
        } else {
            refreshAll(targets, settings, onProgress)
        }
    }

    private suspend fun refreshAll(
        targets: List<MediaResource>,
        settings: AppSettings,
        onProgress: ((completed: Int, total: Int, currentName: String) -> Unit)?,
    ): RefreshRemoteSourcesResult = supervisorScope {
        val semaphore = Semaphore(MAX_CONCURRENT_REMOTE_SCANS)
        val completed = AtomicInteger(0)
        val total = targets.size

        val outcomes = targets.map { resource ->
            async {
                semaphore.withPermit {
                    val failed = refreshSingle(resource, settings)
                    val done = completed.incrementAndGet()
                    onProgress?.invoke(done, total, resource.name)
                    failed
                }
            }
        }.awaitAll()

        val failedSources = outcomes.filterNotNull()
        val refreshedCount = total - failedSources.size
        RefreshRemoteSourcesResult(
            refreshedCount = refreshedCount,
            failedSources = failedSources,
        )
    }

    private suspend fun refreshSingle(
        resource: MediaResource,
        settings: AppSettings,
    ): SkippedSearchSource? {
        val allowHidden = settings.allFiles && settings.showHiddenFiles && resource.showHiddenFiles
        return try {
            val files = getMediaFilesUseCase(
                resource = resource,
                sortMode = SortMode.NAME_ASC,
                sizeFilter = null,
                showHiddenFiles = allowHidden,
                forceFullScan = true,
            ).last()
            cachedFileListRepository.saveCachedFiles(
                resourceId = resource.id,
                files = files,
                lastScanTimestamp = System.currentTimeMillis(),
            )
            null
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: IOException) {
            Timber.w(exception, "UnifiedSearch refresh: network error for resource %d", resource.id)
            SkippedSearchSource(resource.id, resource.name, SkippedSourceReason.OFFLINE)
        } catch (exception: SecurityException) {
            Timber.w(exception, "UnifiedSearch refresh: access denied for resource %d", resource.id)
            SkippedSearchSource(resource.id, resource.name, SkippedSourceReason.OFFLINE)
        } catch (exception: IllegalStateException) {
            Timber.w(exception, "UnifiedSearch refresh: state failure for resource %d", resource.id)
            SkippedSearchSource(resource.id, resource.name, SkippedSourceReason.OFFLINE)
        }
    }

    private companion object {
        const val MAX_CONCURRENT_REMOTE_SCANS = 3
    }
}
