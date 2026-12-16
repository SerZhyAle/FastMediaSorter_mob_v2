package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import androidx.media3.exoplayer.ExoPlayer
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.core.util.CachedMediaMetadataExtractor
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.network.exceptions.BrowseFriendlyErrorResolver
import com.sza.fastmediasorter.data.network.exceptions.LocalNetworkPermissionDeniedException
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.CompanionRecoveryChannel
import com.sza.fastmediasorter.domain.model.FolderUnavailableException
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.GetDeadCompanionRecoveryChannelsUseCase
import com.sza.fastmediasorter.domain.usecase.UpdateResourceUseCase
import com.sza.fastmediasorter.ui.browse.BrowseEvent
import com.sza.fastmediasorter.ui.browse.BrowseState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.coroutines.CoroutineContext

/**
 * Auxiliary loading helpers for the Browse screen:
 * - Formatted loading-error dispatch ([handleLoadingError]).
 * - Background audio-metadata enrichment ([enrichAudioMetadataInBackground]).
 * - ExoPlayer warm-up heuristic ([schedulePlayerWarmupIfEligible]).
 *
 * Holds the mutable [playerWarmupJob] and [audioMetadataEnrichmentJob] so that
 * [BrowseViewModel.cancelScan] / [BrowseViewModel.onCleared] can cancel them via [cancelAll].
 *
 * Extracted from BrowseViewModel (Wave 1 decomposition - IV.1).
 */
// Every parameter is a ViewModel field or callback this extracted helper needs; a holder object would only
// rename the ViewModel's own state, not reduce what the helper depends on.
@Suppress("LongParameterList")
class BrowseLoadingAuxManager(
    private val context: Context,
    private val updateResourceUseCase: UpdateResourceUseCase,
    private val cachedMediaMetadataExtractor: CachedMediaMetadataExtractor,
    private val cachedFileListRepository: CachedFileListRepository,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val exceptionHandler: CoroutineContext,
    private val stateFlow: StateFlow<BrowseState>,
    private val updateState: ((BrowseState) -> BrowseState) -> Unit,
    private val sendEvent: (BrowseEvent) -> Unit,
    private val setLoading: (Boolean) -> Unit,
    private val getSettings: suspend () -> AppSettings,
    private val resourceId: Long,
    private val onHandleError: (Throwable) -> Unit,
    private val getDeadCompanionRecoveryChannels: GetDeadCompanionRecoveryChannelsUseCase
) {
    // ── Mutable jobs (owned here, cancel via cancelAll / cancelPlayerWarmup) ──

    // @Volatile: written on IO (warm-up scheduled after a scan), cancelled/read on main (cancelAll /
    // cancelPlayerWarmup) - without it the cancel edge can read a stale value and miss the live job.
    @Volatile private var playerWarmupJob: Job? = null

    @Volatile private var lastWarmupSignature: String? = null

    @Volatile private var audioMetadataEnrichmentJob: Job? = null

    // S2196: heuristic itself lives in BrowseFriendlyErrorResolver (shared with BrowseViewModel) -
    // was a private duplicate here that had drifted from the ViewModel's copy.
    private fun getFriendlyBrowseErrorMessage(throwable: Throwable): String =
        BrowseFriendlyErrorResolver.message(context, throwable)

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Dispatch a structured, user-friendly error event for loading failures.
     * Updates resource availability to `false` for connectivity errors.
     */
    fun handleLoadingError(resource: MediaResource, e: Throwable) {
        if (e is LocalNetworkPermissionDeniedException) {
            sendEvent(BrowseEvent.ShowLocalNetworkPermissionRequired)
            setLoading(false)
            return
        }
        if (BrowseFriendlyErrorResolver.isPinRefused(e)) {
            Timber.i("BrowseLoadingAuxManager: resource PIN refused for resource %d", resource.id)
            sendEvent(BrowseEvent.RequestResourcePin(resource.id, resource.name))
            setLoading(false)
            return
        }
        // ConnectionThrottle cancellation: video player is active
        if (e is java.util.concurrent.CancellationException &&
            e.message?.contains("Video player priority", ignoreCase = true) == true
        ) {
            Timber.d("BrowseLoadingAuxManager: folder loading blocked by video player throttle")
            sendEvent(BrowseEvent.ShowError(
                message = context.getString(R.string.error_folder_loading_blocked_by_video_player),
                details = buildString {
                    append("${context.getString(R.string.error_details_resource)}: ${resource.name}\n")
                    append("${context.getString(R.string.error_details_path)}: ${resource.path}\n\n")
                    append(context.getString(R.string.error_folder_loading_blocked_by_video_player_details))
                },
                exception = e
            ))
            setLoading(false)
            return
        }

        // Cloud authentication error
        if (resource.type == ResourceType.CLOUD &&
            (e.message?.contains("Google Drive authentication required", ignoreCase = true) == true ||
                e.message?.contains("Not authenticated", ignoreCase = true) == true)
        ) {
            Timber.d("BrowseLoadingAuxManager: Cloud auth error - sending ShowCloudAuthenticationRequired")
            // Clear lastBrowseDate so this resource is not auto-reopened on next startup.
            // Prevents orphaned/unauthenticated cloud resources from showing the error dialog
            // every time the app starts (even if the user never added this resource themselves).
            scope.launch(ioDispatcher) {
                try {
                    updateResourceUseCase(resource.copy(lastBrowseDate = null))
                    Timber.d("BrowseLoadingAuxManager: cleared lastBrowseDate for cloud resource '${resource.name}' (auth error)")
                } catch (ex: Exception) {
                    ex.errorUnlessCancellation("BrowseLoadingAuxManager: failed to clear lastBrowseDate")
                }
            }
            sendEvent(BrowseEvent.ShowCloudAuthenticationRequired(resource.cloudProvider ?: CloudProvider.GOOGLE_DRIVE))
            setLoading(false)
            return
        }

        // Mark resource unavailable when the source itself cannot be reached
        val sourceUnreachable = isSourceUnreachable(resource, e)
        if (sourceUnreachable) {
            // Screen state too: a later full-entity write built from it would restore the old flag.
            updateState { st -> st.copy(resource = st.resource?.copy(isAvailable = false)) }
        }
        scope.launch(ioDispatcher) {
            try {
                if (sourceUnreachable && resource.isAvailable) {
                    updateResourceUseCase(resource.copy(isAvailable = false))
                    Timber.d("BrowseLoadingAuxManager: marked resource unavailable")
                }
            } catch (ex: Exception) {
                ex.errorUnlessCancellation("BrowseLoadingAuxManager: failed to update resource availability")
            }
        }

        val details = buildString {
            append("${context.getString(R.string.error_details_resource)}: ${resource.name}\n")
            append("${context.getString(R.string.error_details_path)}: ${resource.path}\n")
            append("${context.getString(R.string.error_details_resource_type)}: ${resource.type}")
        }

        // S1014: on a browse-scan connectivity failure of a companion/SFTP resource, show localized
        // unreachable guidance instead of a bare timeout - this is the surface the user sees when opening
        // a shared folder that cannot be reached on any address. S4698: the stored access note is never
        // shown here - it is a positive reachability snapshot written at share time, so on a connect
        // failure it states the opposite of what just happened and ignores the app locale.
        val message = companionConnectGuidance(resource, e) ?: getFriendlyBrowseErrorMessage(e)
        val exchangeResourceId = resource.exchangeResourceId
        // S4231: a resource of another own device gets the last channel offered once every live path failed,
        // except when another computer answered with a mismatched host key (security refusal, not unreachable).
        val event = if (exchangeResourceId != null && !BrowseFriendlyErrorResolver.isHostKeyChanged(e)) {
            BrowseEvent.OfferDriveChannel(message, exchangeResourceId, resource.path, resource.name)
        } else {
            BrowseEvent.ShowError(message = message, details = details, exception = e)
        }
        sendEvent(event)
        onHandleError(e)
    }

    /** A lost sub-folder is an ordinary deleted folder; only a lost root takes the whole resource down. */
    private fun isSourceUnreachable(resource: MediaResource, e: Throwable): Boolean = when {
        BrowseFriendlyErrorResolver.isHostKeyChanged(e) -> false
        e is FolderUnavailableException -> e.path.trimEnd('/') == resource.path.trimEnd('/')
        else -> {
            val message = e.message.orEmpty()
            listOf("Connection", "Network", "Authentication", "timed out", "unreachable")
                .any { message.contains(it, ignoreCase = true) }
        }
    }

    /**
     * S1014: actionable access guidance for a browse-scan connectivity failure of a companion-style
     * (SFTP/FTP) resource - the localized unreachable guidance, then one sentence per dead recovery
     * channel. Returns null (fall back to the generic friendly error) for other resource types or
     * non-connectivity failures.
     */
    private fun companionConnectGuidance(resource: MediaResource, e: Throwable): String? {
        if (resource.type == ResourceType.WEAR_WATCH) {
            return context.getString(R.string.paired_watch_not_connected)
        }
        return BrowseFriendlyErrorResolver.peerUnreachableMessage(context, e)
            ?: companionShareMissing(resource, e)
            ?: companionUnreachableGuidance(resource, e)
    }

    /**
     * The server answered and the folder this resource points at is gone, so the address is fine and the
     * recovery channels of [companionGuidance] do not apply. A missing subfolder is an ordinary deleted
     * folder and keeps the generic text.
     */
    private fun companionShareMissing(resource: MediaResource, e: Throwable): String? {
        val browsedPath = stateFlow.value.currentPath
        val atRoot = browsedPath == null || browsedPath.trimEnd('/') == resource.path.trimEnd('/')
        val missing = resource.type == ResourceType.SFTP && resource.isCompanionOrigin && atRoot &&
            BrowseFriendlyErrorResolver.isServerNotFound(e)
        if (!missing) return null
        Timber.i("BrowseLoadingAuxManager: server answered, shared folder missing for resource %d", resource.id)
        return context.getString(R.string.error_companion_share_missing)
    }

    /**
     * The localized unreachable guidance for a browse-scan connectivity failure of a companion-style
     * (SFTP/FTP) resource. S4698: the stored access note is deliberately not part of this text - it is
     * a positive reachability snapshot written at share time, so on a connect failure it states the
     * opposite of what just happened, and it is bilingual regardless of the app locale.
     */
    private fun companionUnreachableGuidance(resource: MediaResource, e: Throwable): String? {
        val isConnectivity = BrowseFriendlyErrorResolver.isConnectivityFailure(e)
        val companion = resource.isCompanionOrigin &&
            (resource.type == ResourceType.SFTP || resource.type == ResourceType.FTP)
        if (!isConnectivity || !companion) return null
        return companionGuidance(resource)
    }

    /**
     * S4513: the default unreachable guidance, then one sentence per recovery channel that cannot
     * find the PC's new address - the generic text alone once kept an owner waiting a month for a reconnect.
     */
    private fun companionGuidance(resource: MediaResource): String {
        val headlineRes = if (resource.isPcCompanionOrigin) {
            R.string.error_companion_unreachable
        } else {
            R.string.error_shared_device_unreachable
        }
        val dead = getDeadCompanionRecoveryChannels(resource)
        val lines = listOf(context.getString(headlineRes)) +
            dead.map { channel ->
                when (channel) {
                    CompanionRecoveryChannel.LOCAL_NETWORK ->
                        context.getString(R.string.error_companion_channel_local_network)
                    CompanionRecoveryChannel.GOOGLE_DRIVE -> context.getString(R.string.error_companion_channel_drive)
                }
            }
        Timber.i("BrowseLoadingAuxManager: companion unreachable, dead recovery channels=%s", dead)
        return lines.joinToString("\n\n")
    }

    /**
     * Lazily enriches audio files with metadata (artist, album, title, duration) in the background.
     * Results are written to UI state, RAM cache, and DB cache.
     */
    fun enrichAudioMetadataInBackground(resource: MediaResource) {
        audioMetadataEnrichmentJob?.cancel()
        audioMetadataEnrichmentJob = scope.launch(ioDispatcher + exceptionHandler) {
            delay(300L) // let UI settle first

            val audioWithoutMeta = stateFlow.value.mediaFiles.filter { file ->
                !file.isDirectory &&
                    file.type == MediaType.AUDIO &&
                    file.artist == null && file.title == null
            }
            if (audioWithoutMeta.isEmpty()) {
                Timber.d("BrowseLoadingAuxManager.enrichAudio: nothing to enrich for resource ${resource.id}")
                return@launch
            }

            Timber.d("BrowseLoadingAuxManager.enrichAudio: enriching ${audioWithoutMeta.size} files")

            val enriched = cachedMediaMetadataExtractor.enrichBatch(
                resourceId = resource.id,
                resourceType = resource.type,
                credentialsId = resource.credentialsId,
                files = audioWithoutMeta
            )
            val enrichedMap = enriched.associateBy { it.path }

            val latestFiles = stateFlow.value.mediaFiles
            var enrichedCount = 0
            val updatedFiles = latestFiles.map { file ->
                val e = enrichedMap[file.path]
                if (e != null && e !== file &&
                    (e.artist != file.artist || e.title != file.title ||
                        e.album != file.album || e.duration != file.duration)
                ) {
                    enrichedCount++
                    file.copy(
                        artist = e.artist ?: file.artist,
                        album = e.album ?: file.album,
                        title = e.title ?: file.title,
                        duration = e.duration ?: file.duration
                    )
                } else file
            }

            if (enrichedCount == 0) {
                Timber.d("BrowseLoadingAuxManager.enrichAudio: no new metadata found")
                return@launch
            }
            Timber.i("BrowseLoadingAuxManager.enrichAudio: enriched $enrichedCount files")

            updateState { it.copy(mediaFiles = updatedFiles) }
            MediaFilesCacheManager.setCachedList(resource.id, updatedFiles)

            if (resource.rememberFileList) {
                try {
                    cachedFileListRepository.saveCachedFiles(resource.id, updatedFiles)
                } catch (ex: Exception) {
                    ex.errorUnlessCancellation("BrowseLoadingAuxManager.enrichAudio: failed to save DB cache")
                }
            }
            cachedMediaMetadataExtractor.logSessionDiagnostics("Browse-enrich")
        }
    }

    /**
     * Schedule an ExoPlayer pre-warm if the file list is predominantly video.
     * Skipped when `settings.enablePlayerWarmup` is false or the list hasn't changed.
     */
    suspend fun schedulePlayerWarmupIfEligible(mediaFiles: List<MediaFile>) {
        val settings = getSettings()
        if (!settings.enablePlayerWarmup) return

        val regularFiles = mediaFiles.filter { !it.isDirectory }
        if (regularFiles.isEmpty()) return

        val videoCount = regularFiles.count { it.type == MediaType.VIDEO }
        val videoRatio = videoCount.toDouble() / regularFiles.size.toDouble()
        if (videoRatio < 0.8) return

        val sig = "${regularFiles.size}:$videoCount:${regularFiles.first().path}:${regularFiles.last().path}"
        if (sig == lastWarmupSignature) return
        lastWarmupSignature = sig

        playerWarmupJob?.cancel()
        playerWarmupJob = scope.launch {
            try {
                withContext(Dispatchers.Main) {
                    Timber.d("BrowseLoadingAuxManager: ExoPlayer warmup start (videoRatio=${"%.2f".format(videoRatio)})")
                    ExoPlayer.Builder(context).build().release()
                }
                Timber.d("BrowseLoadingAuxManager: ExoPlayer warmup done")
            } catch (e: kotlinx.coroutines.CancellationException) {
                Timber.d("BrowseLoadingAuxManager: ExoPlayer warmup cancelled")
                throw e
            } catch (e: Exception) {
                Timber.w(e, "BrowseLoadingAuxManager: ExoPlayer warmup failed (non-critical)")
            }
        }
    }

    /** Cancel the player warmup job (called from cancelScan). */
    fun cancelPlayerWarmup() {
        playerWarmupJob?.cancel()
    }

    /** Cancel all owned jobs (called from onCleared). */
    fun cancelAll() {
        playerWarmupJob?.cancel()
        audioMetadataEnrichmentJob?.cancel()
    }
}
