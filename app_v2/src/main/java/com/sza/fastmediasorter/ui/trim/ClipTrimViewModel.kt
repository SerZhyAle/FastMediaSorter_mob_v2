package com.sza.fastmediasorter.ui.trim

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.ClipMediaKind
import com.sza.fastmediasorter.domain.model.ClipSaveDestination
import com.sza.fastmediasorter.domain.model.ClipTrimDefaults
import com.sza.fastmediasorter.domain.model.ClipTrimMode
import com.sza.fastmediasorter.domain.model.ClipTrimOutcome
import com.sza.fastmediasorter.domain.model.ClipTrimProgress
import com.sza.fastmediasorter.domain.model.ClipTrimSource
import com.sza.fastmediasorter.domain.model.ClipUnavailableReason
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResolvedClipSource
import com.sza.fastmediasorter.domain.trim.ClipSourceResolver
import com.sza.fastmediasorter.domain.trim.MediaClipTrimmer
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.PrepareClipTrimSourceUseCase
import com.sza.fastmediasorter.domain.usecase.SaveTrimmedClipUseCase
import com.sza.fastmediasorter.domain.usecase.TrimMediaClipUseCase
import com.sza.fastmediasorter.ui.common.ConsentGate
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/** Coordinates clip preparation, timeline strip generation, range selection, and clip export. */
@HiltViewModel
class ClipTrimViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val prepareClipTrimSourceUseCase: PrepareClipTrimSourceUseCase,
    private val trimMediaClipUseCase: TrimMediaClipUseCase,
    private val saveTrimmedClipUseCase: SaveTrimmedClipUseCase,
    val getDestinationsUseCase: GetDestinationsUseCase,
    private val mediaClipTrimmer: MediaClipTrimmer,
    private val clipSourceResolver: ClipSourceResolver,
) : ViewModel() {

    data class UiState(
        val isLoading: Boolean = true,
        val downloadPercent: Int = 0,
        val mediaKind: ClipMediaKind = ClipMediaKind.VIDEO,
        val displayName: String = "",
        val resolvedSource: ResolvedClipSource? = null,
        val unavailableReason: ClipUnavailableReason? = null,
        val totalDurationMs: Long = 0L,
        val startMs: Long = 0L,
        val endMs: Long = 0L,
        val outputFileName: String = "",
        val destination: ClipSaveDestination? = null,
        val selectedResourceId: Long? = null,
        val canTrashOriginal: Boolean = false,
        val moveOriginalToTrash: Boolean = false,
        val thumbnails: List<Bitmap> = emptyList(),
        val amplitudes: FloatArray = FloatArray(0),
        val isTrimming: Boolean = false,
        val trimProgress: ClipTrimProgress? = null,
        val willReencode: Boolean = false,
    )

    sealed class Event {
        data class ShowSavedAndFinish(
            val message: String,
            val originalPath: String? = null,
            val replacementPath: String? = null,
        ) : Event()
        data class ShowError(val message: String) : Event()
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events: Flow<Event> = _events.receiveAsFlow()

    val consentGate = ConsentGate()

    private var activeSource: ClipTrimSource? = null
    private var defaultDestination: ClipSaveDestination? = null
    private var trimJob: Job? = null
    private var loaded = false

    fun load(source: ClipTrimSource) {
        if (loaded) return
        loaded = true
        activeSource = source
        _uiState.update {
            it.copy(
                isLoading = true,
                mediaKind = source.mediaKind,
                displayName = source.displayName,
                canTrashOriginal = source.canTrashOriginal,
                moveOriginalToTrash = false,
            )
        }
        viewModelScope.launch {
            val sameFolderDest = resolveInitialDestination(source)
            defaultDestination = sameFolderDest
            when (
                val prepared = prepareClipTrimSourceUseCase(source) { pct ->
                    _uiState.update { it.copy(downloadPercent = pct) }
                }
            ) {
                is PrepareClipTrimSourceUseCase.Result.Unavailable -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            unavailableReason = prepared.reason,
                        )
                    }
                }
                is PrepareClipTrimSourceUseCase.Result.Ready -> {
                    val resolved = prepared.resolved
                    val duration = resolved.metadata.durationMs
                    val defaultName = ClipTrimDefaults.buildDefaultTrimName(
                        source.displayName,
                        resolved.metadata.outputExtension,
                    )
                    val initialMode = mediaClipTrimmer.decideMode(resolved.metadata, 0L, source.mediaKind)
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            resolvedSource = resolved,
                            totalDurationMs = duration,
                            startMs = 0L,
                            endMs = duration,
                            outputFileName = defaultName,
                            destination = sameFolderDest,
                            willReencode = initialMode == ClipTrimMode.RE_ENCODE,
                        )
                    }
                    loadTimelineStrip(resolved, source.mediaKind)
                }
            }
        }
    }

    fun updateRange(startMs: Long, endMs: Long) {
        val current = _uiState.value
        val resolved = current.resolvedSource ?: return
        val nextMode = mediaClipTrimmer.decideMode(resolved.metadata, startMs, current.mediaKind)
        _uiState.update {
            it.copy(
                startMs = startMs,
                endMs = endMs,
                willReencode = nextMode == ClipTrimMode.RE_ENCODE,
            )
        }
    }

    fun updateOutputFileName(name: String) {
        _uiState.update { it.copy(outputFileName = name) }
    }

    fun setMoveOriginalToTrash(enabled: Boolean) {
        _uiState.update { it.copy(moveOriginalToTrash = enabled) }
    }

    fun selectDestination(resource: MediaResource?) {
        if (resource == null) {
            _uiState.update {
                it.copy(
                    destination = defaultDestination,
                    selectedResourceId = null,
                )
            }
        } else {
            val isRemote = resource.type.isNetworkResource
            _uiState.update {
                it.copy(
                    destination = ClipSaveDestination(
                        folderPath = resource.path,
                        displayLabel = resource.name,
                        isRemoteOrCloud = isRemote,
                    ),
                    selectedResourceId = resource.id,
                )
            }
        }
    }

    fun saveClip() {
        val state = _uiState.value
        val resolved = state.resolvedSource
        val destination = state.destination
        if (resolved == null || destination == null || state.isTrimming) return

        val requestedName = ensureExtension(
            state.outputFileName.trim().ifEmpty {
                ClipTrimDefaults.buildDefaultTrimName(state.displayName, resolved.metadata.outputExtension)
            },
            resolved.metadata.outputExtension,
        )

        _uiState.update { it.copy(isTrimming = true, trimProgress = null) }
        trimJob = viewModelScope.launch {
            runTrimAndSave(resolved, destination, state, requestedName)
        }
    }

    private suspend fun runTrimAndSave(
        resolved: ResolvedClipSource,
        destination: ClipSaveDestination,
        state: UiState,
        requestedName: String,
    ) {
        try {
            val trimResult = trimMediaClipUseCase(
                resolved = resolved,
                startMs = state.startMs,
                endMs = state.endMs,
                mediaKind = state.mediaKind,
            ) { progress ->
                _uiState.update { it.copy(trimProgress = progress) }
            }
            val output = trimResult.getOrNull()
            if (output == null) {
                _uiState.update { it.copy(isTrimming = false, trimProgress = null) }
                _events.send(Event.ShowError(context.getString(R.string.clip_trim_error_save_failed)))
            } else {
                _uiState.update { it.copy(trimProgress = ClipTrimProgress.Uploading) }
                val outcome = saveTrimmedClipUseCase(
                    tempOutputFile = output.outputFile,
                    requestedFileName = requestedName,
                    destination = destination,
                    moveOriginalToTrash = state.moveOriginalToTrash && state.canTrashOriginal,
                    originalPath = activeSource?.sourcePath,
                    askConsent = { consentGate.ask(it) },
                )
                handleSaveOutcome(outcome)
            }
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            Timber.e(e, "ClipTrimViewModel: save IO failed")
            _uiState.update { it.copy(isTrimming = false, trimProgress = null) }
            _events.send(Event.ShowError(context.getString(R.string.clip_trim_error_save_failed)))
        } catch (e: IllegalStateException) {
            e.rethrowIfCancellation()
            Timber.e(e, "ClipTrimViewModel: save state failed")
            _uiState.update { it.copy(isTrimming = false, trimProgress = null) }
            _events.send(Event.ShowError(context.getString(R.string.clip_trim_error_save_failed)))
        }
    }

    fun cancelActiveTrim() {
        mediaClipTrimmer.cancel()
        trimJob?.cancel()
        trimJob = null
        _uiState.update { it.copy(isTrimming = false, trimProgress = null) }
    }

    private suspend fun handleSaveOutcome(outcome: ClipTrimOutcome) {
        _uiState.update { it.copy(isTrimming = false, trimProgress = null) }
        when (outcome) {
            is ClipTrimOutcome.Saved -> {
                val saved = context.getString(R.string.clip_trim_saved, outcome.savedName)
                val msg = when {
                    outcome.originalDeletedForGood ->
                        "$saved ${context.getString(R.string.delete_trash_unavailable_fallback_to_hard_delete)}"
                    outcome.originalInSystemTrash ->
                        "$saved ${context.getString(R.string.delete_moved_to_system_trash)}"
                    else -> saved
                }
                _events.send(Event.ShowSavedAndFinish(msg, activeSource?.sourcePath, outcome.replacementPath))
            }
            is ClipTrimOutcome.SavedOriginalTrashFailed -> {
                val msg = context.getString(R.string.clip_trim_saved_trash_failed)
                _events.send(Event.ShowSavedAndFinish(msg))
            }
            is ClipTrimOutcome.Failed -> {
                _events.send(Event.ShowError(context.getString(R.string.clip_trim_error_save_failed)))
            }
        }
    }

    private suspend fun loadTimelineStrip(resolved: ResolvedClipSource, mediaKind: ClipMediaKind) {
        if (mediaKind == ClipMediaKind.VIDEO) {
            val frames = mediaClipTrimmer.extractVideoThumbnails(
                resolved.localFile,
                THUMBNAIL_COUNT,
                THUMBNAIL_WIDTH_PX,
                THUMBNAIL_HEIGHT_PX,
            )
            _uiState.update { it.copy(thumbnails = frames) }
        } else {
            val bars = mediaClipTrimmer.extractAudioAmplitudes(resolved.localFile, AMPLITUDE_BUCKET_COUNT)
            _uiState.update { it.copy(amplitudes = bars) }
        }
    }

    private suspend fun resolveInitialDestination(source: ClipTrimSource): ClipSaveDestination {
        val parentFolder = clipSourceResolver.resolveSameFolderPath(source.sourcePath)
        return if (parentFolder != null) {
            val isRemote = parentFolder.contains("://") || parentFolder.startsWith("cloud:/")
            ClipSaveDestination(
                folderPath = parentFolder,
                displayLabel = context.getString(R.string.clip_trim_destination_same_folder),
                isRemoteOrCloud = isRemote,
            )
        } else {
            val fallbackDest = getDestinationsUseCase.invoke().first().firstOrNull()
            if (fallbackDest != null) {
                ClipSaveDestination(
                    folderPath = fallbackDest.path,
                    displayLabel = fallbackDest.name,
                    isRemoteOrCloud = fallbackDest.type.isNetworkResource,
                )
            } else {
                val moviesDir = context.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES)
                    ?: context.filesDir
                ClipSaveDestination(
                    folderPath = moviesDir.absolutePath,
                    displayLabel = moviesDir.name,
                    isRemoteOrCloud = false,
                )
            }
        }
    }

    private fun ensureExtension(name: String, requiredExt: String): String {
        val ext = requiredExt.trimStart('.')
        return if (name.endsWith(".$ext", ignoreCase = true)) name else "$name.$ext"
    }

    override fun onCleared() {
        mediaClipTrimmer.cancel()
        val state = _uiState.value
        state.resolvedSource?.let { resolved ->
            if (resolved.isTempCopy) {
                clipSourceResolver.cleanupTempFile(resolved.localFile)
            }
        }
        state.thumbnails.forEach { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        super.onCleared()
    }

    private companion object {
        const val THUMBNAIL_COUNT = 8
        const val THUMBNAIL_WIDTH_PX = 120
        const val THUMBNAIL_HEIGHT_PX = 96
        const val AMPLITUDE_BUCKET_COUNT = 48
    }
}
