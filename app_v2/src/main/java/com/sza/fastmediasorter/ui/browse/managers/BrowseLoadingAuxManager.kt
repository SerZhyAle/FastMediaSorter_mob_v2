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
import com.sza.fastmediasorter.domain.model.WatchFilesException
import com.sza.fastmediasorter.domain.model.WatchFilesFailure
import com.sza.fastmediasorter.domain.usecase.GetDeadCompanionRecoveryChannelsUseCase
import com.sza.fastmediasorter.domain.usecase.UpdateResourceUseCase
import com.sza.fastmediasorter.ui.browse.BrowseEvent
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.BrowseUnreachableState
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

        reportLoadingFailure(resource, e)
        onHandleError(e)
    }

    /** Picks the one surface that tells the user about a failed scan. */
    private fun reportLoadingFailure(resource: MediaResource, e: Throwable) {
        // Mark resource unavailable when the source itself cannot be reached
        val sourceUnreachable = isSourceUnreachable(resource, e)
        val guidance = companionConnectGuidance(resource, e)
        val message = guidance?.primaryMessage ?: getFriendlyBrowseErrorMessage(e)
        val details = buildErrorDetails(resource)
        val exchangeResourceId = resource.exchangeResourceId
        val offerDriveChannel = exchangeResourceId != null && !BrowseFriendlyErrorResolver.isHostKeyChanged(e)
        val remainingFiles = filesLeftAfter(e)
        val shownByErrorState = remainingFiles.isEmpty() && isShownByErrorState(e, guidance)

        if (sourceUnreachable) {
            recordUnreachableState(
                resource,
                message,
                guidance?.driveRecoveryAdvice,
                offerDriveChannel,
                remainingFiles,
            )
        } else if (shownByErrorState) {
            // The error state prefers this message to the current one, so an older failure must not stay in it.
            updateState { it.copy(unreachableState = null) }
        }

        // S4231: a resource of another own device gets the last channel offered once every live path failed,
        // except when another computer answered with a mismatched host key (security refusal, not unreachable).
        when {
            exchangeResourceId != null && offerDriveChannel -> {
                sendEvent(BrowseEvent.OfferDriveChannel(message, exchangeResourceId, resource.path, resource.name))
            }
            sourceUnreachable || shownByErrorState -> {
                dispatchPersistentError(message, details, e)
            }
            else -> {
                sendEvent(BrowseEvent.ShowError(message = message, details = details, exception = e))
            }
        }
    }

    /** A lost folder takes its rows with it (`BrowseViewModel.handleError`); any other failure keeps them. */
    private fun filesLeftAfter(e: Throwable): List<MediaFile> =
        if (e is FolderUnavailableException) emptyList() else stateFlow.value.mediaFiles

    /**
     * An empty list shows the friendly text in the centre until the next load, so a Snackbar would repeat it.
     * Companion guidance is a different text, and a changed host key needs its event for the re-pin dialog.
     */
    private fun isShownByErrorState(e: Throwable, guidance: CompanionGuidance?): Boolean =
        guidance == null && !BrowseFriendlyErrorResolver.isHostKeyChanged(e)

    private fun buildErrorDetails(resource: MediaResource): String = buildString {
        append("${context.getString(R.string.error_details_resource)}: ${resource.name}\n")
        append("${context.getString(R.string.error_details_path)}: ${resource.path}\n")
        append("${context.getString(R.string.error_details_resource_type)}: ${resource.type}")
    }

    private fun recordUnreachableState(
        resource: MediaResource,
        message: String,
        driveAdvice: String?,
        offerDriveChannel: Boolean,
        preservedFiles: List<MediaFile>,
    ) {
        // Restore the RAM cache from the preserved visible list so tapping a cached photo opens
        // without triggering a redundant 10 s network scan in PlayerMediaFilesLoader.
        if (preservedFiles.isNotEmpty()) {
            MediaFilesCacheManager.setCachedList(resourceId, preservedFiles)
        }
        val startCollapsed = offerDriveChannel || preservedFiles.isEmpty()
        // Screen state too: a later full-entity write built from it would restore the old flag.
        updateState { st ->
            st.copy(
                resource = st.resource?.copy(isAvailable = false),
                unreachableState = BrowseUnreachableState(
                    message = message,
                    driveRecoveryAdvice = if (offerDriveChannel) null else driveAdvice,
                    isPcCompanion = resource.isPcCompanionOrigin,
                    alertDismissed = startCollapsed,
                ),
            )
        }
        persistResourceUnavailable(resource)
    }

    private fun persistResourceUnavailable(resource: MediaResource) {
        scope.launch(ioDispatcher) {
            try {
                if (resource.isAvailable) {
                    updateResourceUseCase(resource.copy(isAvailable = false))
                    Timber.d("BrowseLoadingAuxManager: marked resource unavailable")
                }
            } catch (ex: Exception) {
                ex.errorUnlessCancellation("BrowseLoadingAuxManager: failed to update resource availability")
            }
        }
    }

    /**
     * When showDetailedErrors is off (default), the persistent in-screen banner or empty error view
     * owns the message instead of a short-lived Snackbar. Detailed mode still opens
     * ScrollableTextDialog and collapses the banner to the quiet stale-list strip behind it.
     */
    private fun dispatchPersistentError(message: String, details: String, e: Throwable) {
        scope.launch(ioDispatcher + exceptionHandler) {
            val detailed = try {
                getSettings().showDetailedErrors
            } catch (ex: Exception) {
                ex.errorUnlessCancellation("BrowseLoadingAuxManager: failed to read showDetailedErrors")
                false
            }
            if (detailed) {
                updateState { st ->
                    st.copy(unreachableState = st.unreachableState?.copy(alertDismissed = true))
                }
                sendEvent(BrowseEvent.ShowError(message = message, details = details, exception = e))
            } else {
                Timber.e("BrowseLoadingAuxManager: persistent error surface shown: %s", message)
            }
        }
    }

    /** A lost sub-folder is an ordinary deleted folder; only a lost root takes the whole resource down. */
    private fun isSourceUnreachable(resource: MediaResource, e: Throwable): Boolean = when {
        BrowseFriendlyErrorResolver.isHostKeyChanged(e) -> false
        e is FolderUnavailableException -> e.path.trimEnd('/') == resource.path.trimEnd('/')
        BrowseFriendlyErrorResolver.isConnectivityFailure(e) -> true
        companionShareMissing(resource, e) != null -> true
        else -> {
            val message = e.message.orEmpty()
            listOf("Connection", "Network", "Authentication", "timed out", "unreachable")
                .any { message.contains(it, ignoreCase = true) }
        }
    }

    private data class CompanionGuidance(
        val primaryMessage: String,
        val driveRecoveryAdvice: String? = null,
    )

    /**
     * S1014: actionable access guidance for a browse-scan connectivity failure of a companion-style
     * (SFTP/FTP) resource - the localized unreachable guidance, plus any separate Google Drive
     * recovery advice only when Drive can help. Returns null for other resource types or
     * non-connectivity failures.
     */
    private fun companionConnectGuidance(resource: MediaResource, e: Throwable): CompanionGuidance? {
        if (resource.type == ResourceType.WEAR_WATCH) {
            val reason = generateSequence(e) { it.cause }.filterIsInstance<WatchFilesException>().firstOrNull()?.reason
            return CompanionGuidance(
                context.getString((reason ?: WatchFilesFailure.NOT_CONNECTED).messageRes)
            )
        }
        return BrowseFriendlyErrorResolver.peerUnreachableMessage(context, e)?.let { CompanionGuidance(it) }
            ?: companionShareMissing(resource, e)?.let { CompanionGuidance(it) }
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
    private fun companionUnreachableGuidance(resource: MediaResource, e: Throwable): CompanionGuidance? {
        val isConnectivity = BrowseFriendlyErrorResolver.isConnectivityFailure(e)
        val companion = resource.isCompanionOrigin &&
            (resource.type == ResourceType.SFTP || resource.type == ResourceType.FTP)
        if (!isConnectivity || !companion) return null
        return companionGuidance(resource)
    }

    /**
     * S4513: the default unreachable guidance, with local-network permission guidance inline when
     * denied and Google Drive sign-in advice separated so it can be offered only when it can help.
     */
    private fun companionGuidance(resource: MediaResource): CompanionGuidance {
        val headlineRes = if (resource.isPcCompanionOrigin) {
            R.string.error_companion_unreachable
        } else {
            R.string.error_shared_device_unreachable
        }
        val dead = getDeadCompanionRecoveryChannels(resource)
        val primaryLines = buildList {
            add(context.getString(headlineRes))
            if (CompanionRecoveryChannel.LOCAL_NETWORK in dead) {
                add(context.getString(R.string.error_companion_channel_local_network))
            }
        }
        val driveAdvice = if (CompanionRecoveryChannel.GOOGLE_DRIVE in dead) {
            context.getString(R.string.error_companion_channel_drive)
        } else {
            null
        }
        Timber.i("BrowseLoadingAuxManager: companion unreachable, dead recovery channels=%s", dead)
        return CompanionGuidance(
            primaryMessage = primaryLines.joinToString("\n\n"),
            driveRecoveryAdvice = driveAdvice,
        )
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
