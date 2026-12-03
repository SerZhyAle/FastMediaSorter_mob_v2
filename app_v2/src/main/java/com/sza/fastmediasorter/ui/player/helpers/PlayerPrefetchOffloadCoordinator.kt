package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.Player
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.data.local.db.StreamingCacheEntry
import com.sza.fastmediasorter.domain.model.CleanupPromptRequest
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.OffloadOffer
import com.sza.fastmediasorter.domain.model.PrefetchCacheMultiplier
import com.sza.fastmediasorter.domain.model.PrefetchPlan
import com.sza.fastmediasorter.domain.model.StreamingCacheCleanupMode
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.StreamingCacheRepository
import com.sza.fastmediasorter.domain.usecase.StreamOffloadUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Stream-offload orchestration for PlayerViewModel: viability verdict on open, buffering progress,
 * stall escalation, the download job, the local-copy playback override and the cleanup of copies.
 *
 * A local copy changes only where the player reads; `PlayerState.files` keeps the original
 * address, so delete, move, rename, share and favorite keep acting on the remote file.
 * The viability plan is never published to [prefetchPlan]: that flow feeds buffering, and the
 * formula's buffers without a measurement are smaller than the current defaults.
 *
 * [scope] is the view-model scope; [appScope] outlives the screen and runs every deletion, which
 * would otherwise be cancelled together with the screen that requested it.
 */
@Suppress("TooManyFunctions")
class PlayerPrefetchOffloadCoordinator(
    private val scope: CoroutineScope,
    private val appScope: CoroutineScope,
    private val settingsRepository: SettingsRepository,
    private val streamOffloadUseCase: StreamOffloadUseCase,
    private val streamingCacheRepository: StreamingCacheRepository,
    private val offerManager: StreamOffloadOfferManager
) {

    private data class Session(
        val file: MediaFile,
        val evaluation: StreamOffloadOfferManager.Evaluation
    )

    /** Exposed so PlayerPrefetchManager can gate overlay + offload offer without a separate DI injection. */
    val prefetchCacheMultiplier: StateFlow<PrefetchCacheMultiplier> =
        settingsRepository.getSettings()
            .map { it.prefetchCacheMultiplier }
            .stateIn(scope, SharingStarted.Eagerly, PrefetchCacheMultiplier.DEFAULT)

    private val _prefetchPlan = MutableStateFlow<PrefetchPlan?>(null)
    val prefetchPlan: StateFlow<PrefetchPlan?> = _prefetchPlan.asStateFlow()

    private val _prefetchProgress = MutableStateFlow(PrefetchProgress.EMPTY)
    val prefetchProgress: StateFlow<PrefetchProgress> = _prefetchProgress.asStateFlow()

    // Pipes the active tracker's StateFlow into ours; cancelled on rebind.
    private var prefetchProgressBridge: Job? = null

    private val _offloadOffer = MutableSharedFlow<OffloadOffer>(extraBufferCapacity = 1)
    val offloadOffer: SharedFlow<OffloadOffer> = _offloadOffer.asSharedFlow()

    private val _offloadProgress = MutableStateFlow<StreamOffloadUseCase.OffloadProgress?>(null)
    val offloadProgress: StateFlow<StreamOffloadUseCase.OffloadProgress?> = _offloadProgress.asStateFlow()

    private val _cleanupPrompt = MutableSharedFlow<CleanupPromptRequest>(extraBufferCapacity = 1)
    val cleanupPrompt: SharedFlow<CleanupPromptRequest> = _cleanupPrompt.asSharedFlow()

    /** The offer sheet was dismissed without a download: the paused stream resumes. */
    private val _offloadDeclined = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val offloadDeclined: SharedFlow<Unit> = _offloadDeclined.asSharedFlow()

    private var offloadJob: Job? = null
    private var sessionJob: Job? = null
    private var stallJob: Job? = null
    private var stallTracker: PrefetchProgressTracker? = null
    private var currentFile: MediaFile? = null

    @Volatile
    private var session: Session? = null

    /** Original path -> local copy, for every copy known to this player session. */
    private val localCopies = ConcurrentHashMap<String, StreamingCacheEntry>()

    /** One offer per file per player session, whichever of open or stall raised it first. */
    private val offeredPaths: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var currentLocalCopyEntry: StreamingCacheEntry? = null

    fun updatePrefetchPlan(plan: PrefetchPlan) {
        _prefetchPlan.value = plan
        Timber.d(
            "PlayerPrefetchOffloadCoordinator: prefetchPlan updated viability=%s target=%ds",
            plan.viability,
            plan.targetPrefetchSec
        )
    }

    private fun bindPrefetchTracker(tracker: PrefetchProgressTracker) {
        prefetchProgressBridge?.cancel()
        _prefetchProgress.value = tracker.prefetchProgress.value
        prefetchProgressBridge = scope.launch {
            tracker.prefetchProgress.collect { _prefetchProgress.value = it }
        }
    }

    private fun unbindPrefetchTracker() {
        prefetchProgressBridge?.cancel()
        prefetchProgressBridge = null
        _prefetchProgress.value = PrefetchProgress.EMPTY
    }

    // ── Playback source ────────────────────────────────────────────────────────

    /**
     * Local copy to read instead of [originalPath], or null to stream. A saved copy from an earlier
     * session is found by its original address and checked on disk before it is trusted.
     */
    suspend fun resolveLocalPlayback(originalPath: String): String? =
        localCopies[originalPath]?.localPath ?: findSavedCopy(originalPath)?.localPath

    private suspend fun findSavedCopy(originalPath: String): StreamingCacheEntry? {
        val saved = withContext(Dispatchers.IO) {
            runCatching { streamingCacheRepository.findByOriginalUri(originalPath) }
                .onFailure { it.rethrowIfCancellation() }
                .getOrNull()
                ?.takeIf { File(it.localPath).isFile }
        } ?: return null
        localCopies[originalPath] = saved
        currentLocalCopyEntry = saved
        appScope.launch {
            runCatching { streamingCacheRepository.touchPlayed(saved.resourceHash) }
                .onFailure { it.warnUnlessCancellation("PlayerPrefetchOffloadCoordinator: touchPlayed failed") }
        }
        Timber.d("PlayerPrefetchOffloadCoordinator: reusing saved local copy for %s", originalPath)
        return saved
    }

    // ── Session start and stall escalation ─────────────────────────────────────

    /**
     * Called when a video opens. Applies the cleanup mode to the previous file's copy, then
     * evaluates the new file and raises the offer when the measured speed cannot carry it.
     */
    fun onVideoSessionStarted(file: MediaFile, resource: MediaResource?, credentialsId: String?) {
        val previousCopy = currentLocalCopyEntry
        if (previousCopy != null && previousCopy.originalUri != file.path) {
            requestCleanupIfNeeded(allowPrompt = true)
        }
        detachStallTracker()
        currentFile = file
        session = null
        sessionJob?.cancel()
        sessionJob = scope.launch {
            if (resolveLocalPlayback(file.path) != null) return@launch
            if (prefetchCacheMultiplier.value == PrefetchCacheMultiplier.LESS) return@launch
            val evaluation = withContext(Dispatchers.IO) {
                offerManager.evaluate(file, resource, credentialsId)
            } ?: return@launch
            session = Session(file, evaluation)
            Timber.d(
                "PlayerPrefetchOffloadCoordinator: viability=%s for %s",
                evaluation.plan.viability,
                file.name
            )
            if (!evaluation.isViable) emitOfferOnce(file.path, evaluation.offer)
            stallTracker?.updatePlan(evaluation.plan)
        }
    }

    /**
     * Called after every network player build. The tracker feeds [prefetchProgress] at once;
     * stall escalation starts working when the speed verdict exists. [target] is null for a
     * player that has no buffering overlay.
     */
    fun attachStallTracker(player: Player, target: BufferingTarget?) {
        detachStallTracker()
        val file = currentFile
        if (target == null || file?.type != MediaType.VIDEO || localCopies.containsKey(file.path)) return
        val tracker = PrefetchProgressTracker(scope)
        tracker.attach(player, session?.evaluation?.plan, target)
        stallTracker = tracker
        bindPrefetchTracker(tracker)
        stallJob = scope.launch {
            tracker.escalation.collect { event ->
                val current = session
                if (current != null && event.crossesToNotViable) {
                    Timber.d("PlayerPrefetchOffloadCoordinator: %d stalls - stream no longer viable", event.stallCount)
                    emitOfferOnce(current.file.path, current.evaluation.offer)
                }
            }
        }
    }

    fun detachStallTracker() {
        stallJob?.cancel()
        stallJob = null
        stallTracker?.detach()
        stallTracker = null
        unbindPrefetchTracker()
    }

    private fun emitOfferOnce(originalPath: String, offer: OffloadOffer) {
        if (prefetchCacheMultiplier.value == PrefetchCacheMultiplier.LESS) return
        if (!offeredPaths.add(originalPath)) return
        emitOffloadOffer(offer)
    }

    fun emitOffloadOffer(offer: OffloadOffer) {
        Timber.d(
            "PlayerPrefetchOffloadCoordinator: emitOffloadOffer size=%d speed=%s enoughSpace=%s",
            offer.fileSizeBytes,
            offer.speedMbps?.toString() ?: "n/a",
            offer.hasEnoughSpace
        )
        _offloadOffer.tryEmit(offer)
    }

    // ── Download ───────────────────────────────────────────────────────────────

    fun acceptOffload(offer: OffloadOffer) {
        offloadJob?.cancel()
        offloadJob = scope.launch {
            try {
                streamOffloadUseCase.run(offer.request).collect { progress ->
                    if (progress is StreamOffloadUseCase.OffloadProgress.Completed) {
                        Timber.d("PlayerPrefetchOffloadCoordinator: offload completed -> %s", progress.entry.localPath)
                        switchToLocalFile(progress.entry)
                    }
                    _offloadProgress.value = progress
                }
            } catch (ce: CancellationException) {
                Timber.d("PlayerPrefetchOffloadCoordinator: offload job cancelled")
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "PlayerPrefetchOffloadCoordinator: offload failed unexpectedly")
                _offloadProgress.value = StreamOffloadUseCase.OffloadProgress.Failed(
                    StreamOffloadUseCase.FailureReason.DOWNLOAD_FAILED,
                    t.message
                )
            }
        }
    }

    fun declineOffload(@Suppress("UNUSED_PARAMETER") offer: OffloadOffer) {
        Timber.d("PlayerPrefetchOffloadCoordinator: offload declined - streaming continues")
        _offloadDeclined.tryEmit(Unit)
    }

    fun cancelOffload() {
        offloadJob?.cancel()
        offloadJob = null
        _offloadProgress.value = StreamOffloadUseCase.OffloadProgress.Cancelled
        Timber.d("PlayerPrefetchOffloadCoordinator: offload cancelled by user")
    }

    /**
     * Register the downloaded copy as the read source for its original address. The file list
     * is left untouched; the player re-opens the same file and the override routes it locally.
     */
    fun switchToLocalFile(entry: StreamingCacheEntry) {
        localCopies[entry.originalUri] = entry
        currentLocalCopyEntry = entry
        detachStallTracker()
    }

    // ── Cleanup ────────────────────────────────────────────────────────────────

    /** The copy of the file being left, when the cleanup mode is ASK; null otherwise. */
    suspend fun pendingCleanupPrompt(): CleanupPromptRequest? {
        val entry = currentLocalCopyEntry ?: return null
        val mode = cleanupMode()
        return if (mode == StreamingCacheCleanupMode.ASK) CleanupPromptRequest(entry) else null
    }

    fun hasCurrentLocalCopy(): Boolean = currentLocalCopyEntry != null

    /** Forget the current copy without touching it: the exit prompt already took the answer. */
    fun clearCurrentLocalCopy() {
        currentLocalCopyEntry = null
    }

    /**
     * Apply the cleanup mode to the copy of the file being left. Runs on [appScope] so a call
     * from the screen's last callback still completes. With [allowPrompt] false (no screen left
     * to ask on) mode ASK keeps the copy for the age-based cleanup worker.
     */
    fun requestCleanupIfNeeded(allowPrompt: Boolean) {
        val entry = currentLocalCopyEntry ?: return
        currentLocalCopyEntry = null
        appScope.launch {
            when (cleanupMode()) {
                StreamingCacheCleanupMode.AUTO_DELETE -> {
                    Timber.d("PlayerPrefetchOffloadCoordinator: cleanup AUTO_DELETE -> %s", entry.resourceHash)
                    deleteEntry(entry)
                }
                StreamingCacheCleanupMode.AUTO_KEEP ->
                    Timber.d("PlayerPrefetchOffloadCoordinator: cleanup AUTO_KEEP -> retained %s", entry.resourceHash)
                StreamingCacheCleanupMode.ASK ->
                    if (allowPrompt) _cleanupPrompt.tryEmit(CleanupPromptRequest(entry))
            }
        }
    }

    fun deleteLocalCopy(entry: StreamingCacheEntry) {
        appScope.launch { deleteEntry(entry) }
    }

    private suspend fun deleteEntry(entry: StreamingCacheEntry) {
        localCopies.remove(entry.originalUri)
        withContext(Dispatchers.IO) {
            runCatching {
                streamingCacheRepository.delete(entry.resourceHash)
                File(entry.localPath).delete()
            }.onFailure {
                it.warnUnlessCancellation("PlayerPrefetchOffloadCoordinator: deleteLocalCopy failed")
            }
        }
        Timber.d("PlayerPrefetchOffloadCoordinator: deleteLocalCopy complete - %s", entry.resourceHash)
    }

    private suspend fun cleanupMode(): StreamingCacheCleanupMode =
        runCatching { settingsRepository.getSettings().first().streamingCacheCleanupMode }
            .onFailure { it.rethrowIfCancellation() }
            .getOrDefault(StreamingCacheCleanupMode.DEFAULT)
}
