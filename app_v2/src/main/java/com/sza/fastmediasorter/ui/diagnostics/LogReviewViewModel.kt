package com.sza.fastmediasorter.ui.diagnostics

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.logging.DiagnosticArchive
import com.sza.fastmediasorter.core.logging.LogArchiveEntry
import com.sza.fastmediasorter.core.security.SecretMasker
import com.sza.fastmediasorter.domain.model.diagnostics.LogArchiveBuildResult
import com.sza.fastmediasorter.domain.usecase.diagnostics.BuildLogArchiveUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.DiscardLogArchiveUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.ReadLogEntryPreviewUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.SaveLogArchiveToDocumentUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.SelectLogArchiveUseCase
import com.sza.fastmediasorter.ui.diagnostics.helpers.LogHandoffRequest
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the review screen shows; [archiveName] is null while building and when the build failed. */
data class LogReviewUiState(
    val loading: Boolean = true,
    val archiveName: String? = null,
    val archiveBytes: Long = 0L,
    val entries: List<LogArchiveEntry> = emptyList(),
    val message: String = "",
    val buildFailed: Boolean = false,
    /** Names of the entries the user left out; the environment summary is never among them. */
    val leftOut: Set<String> = emptySet(),
    /** True while the copy without [leftOut] is written. */
    val selecting: Boolean = false,
) {
    /** Nothing can be sent before the archive on hand matches what the screen shows. */
    val ready: Boolean get() = !loading && !selecting
}

sealed interface LogReviewEvent {
    data object NoLogs : LogReviewEvent
    data object Finish : LogReviewEvent
    data class ShowPreview(val title: String, val text: String, val partial: Boolean) : LogReviewEvent
    data object PreviewUnavailable : LogReviewEvent
    data object SaveDone : LogReviewEvent
    data object SaveFailed : LogReviewEvent
    data object SelectionFailed : LogReviewEvent
}

/**
 * S5133: state of the pre-send review (DIAGNOSTIC-REPORT 0.16 items 1 and 4). The archive is built once per
 * instance, so a rotation keeps it; leaving without a handoff deletes the temporary copy.
 *
 * A handed-off copy is never deleted here: the receiving app may read the stream long after the chooser
 * returned. The flag lives in [SavedStateHandle] because a restored instance that rebuilt the archive would
 * delete that copy - the builder clears every earlier archive first - so a restored, handed-off review only
 * closes.
 */
@HiltViewModel
class LogReviewViewModel @Inject constructor(
    private val savedState: SavedStateHandle,
    private val buildLogArchive: BuildLogArchiveUseCase,
    private val readLogEntryPreview: ReadLogEntryPreviewUseCase,
    private val discardLogArchive: DiscardLogArchiveUseCase,
    private val saveLogArchiveToDocument: SaveLogArchiveToDocumentUseCase,
    private val selectLogArchive: SelectLogArchiveUseCase,
    @ApplicationScope private val appScope: CoroutineScope,
) : ViewModel() {

    private val _state = MutableStateFlow(LogReviewUiState())
    val state: StateFlow<LogReviewUiState> = _state.asStateFlow()

    private val _events = Channel<LogReviewEvent>(Channel.BUFFERED)
    val events: Flow<LogReviewEvent> = _events.receiveAsFlow()

    /** The archive as built; the preview of a left-out entry reads it. */
    private var full: LogArchiveBuildResult.Built? = null

    /** What a handoff or a save sends: [full], or its copy without the left-out entries. */
    private var outgoing: LogArchiveBuildResult.Built? = null
    private var outgoingLeftOut: Set<String> = emptySet()
    private var selectionJob: Job? = null

    private val subject: String = savedState.get<String>(LogReviewActivity.EXTRA_SUBJECT).orEmpty()
    private val body: String = savedState.get<String>(LogReviewActivity.EXTRA_BODY).orEmpty()
    private val fallbackText: String? = savedState.get<String>(LogReviewActivity.EXTRA_FALLBACK_TEXT)

    private val handedOff: Boolean
        get() = savedState.get<Boolean>(KEY_HANDED_OFF) == true

    init {
        if (handedOff) {
            _events.trySend(LogReviewEvent.Finish)
        } else {
            viewModelScope.launch { build() }
        }
    }

    private suspend fun build() {
        when (val result = buildLogArchive()) {
            is LogArchiveBuildResult.Built -> {
                full = result
                outgoing = result
                _state.value = LogReviewUiState(
                    loading = false,
                    archiveName = result.archive.file.name,
                    archiveBytes = result.archiveBytes,
                    entries = result.archive.entries,
                    message = composeMessage(includeFallback = false),
                )
                restoreSelection(result)
            }
            LogArchiveBuildResult.NoLogs -> _events.send(LogReviewEvent.NoLogs)
            LogArchiveBuildResult.Failed -> _state.value = LogReviewUiState(
                loading = false,
                message = composeMessage(includeFallback = true),
                buildFailed = true,
            )
        }
    }

    /** The ticks of a review rebuilt after a process death come back for the entries that still exist. */
    private fun restoreSelection(built: LogArchiveBuildResult.Built) {
        val saved = savedState.get<ArrayList<String>>(KEY_LEFT_OUT).orEmpty()
        val present = built.archive.entries.map { it.name }.toSet()
        val leftOut = saved.filter { it in present }.toSet()
        if (leftOut.isNotEmpty()) select(leftOut)
    }

    fun onEntryIncludedChanged(name: String, included: Boolean) {
        if (name == DiagnosticArchive.ENVIRONMENT_ENTRY) return
        val current = _state.value.leftOut
        val next = if (included) current - name else current + name
        if (next != current) select(next)
    }

    private fun select(leftOut: Set<String>) {
        val source = full ?: return
        savedState[KEY_LEFT_OUT] = ArrayList(leftOut)
        selectionJob?.cancel()
        _state.update { it.copy(leftOut = leftOut, selecting = true) }
        selectionJob = viewModelScope.launch {
            val selected = if (leftOut.isEmpty()) source else selectLogArchive(source.archive, leftOut)
            if (selected == null) {
                revertSelection()
            } else {
                outgoing = selected
                outgoingLeftOut = leftOut
                _state.update { it.copy(archiveBytes = selected.archiveBytes, selecting = false) }
            }
        }
    }

    /** The ticks go back to what [outgoing] holds, so the screen never differs from what is sent. */
    private suspend fun revertSelection() {
        savedState[KEY_LEFT_OUT] = ArrayList(outgoingLeftOut)
        _state.update { it.copy(leftOut = outgoingLeftOut, selecting = false) }
        _events.send(LogReviewEvent.SelectionFailed)
    }

    /** The message carries error text and, on a failed build, crash text: it is masked like the logs are. */
    private fun composeMessage(includeFallback: Boolean): String {
        val raw = if (includeFallback && !fallbackText.isNullOrBlank()) "$body\n\n$fallbackText" else body
        return SecretMasker.sanitize(raw).take(MESSAGE_LIMIT_CHARS)
    }

    /** Kept in saved state, so the typed text outlives the process while a mail app is in front. */
    fun onDescriptionChanged(text: String) {
        savedState[KEY_DESCRIPTION] = text
    }

    /** The message as it leaves: the user's own words first, masked like the rest. */
    fun outgoingMessage(): String {
        val generated = _state.value.message
        val typed = savedState.get<String>(KEY_DESCRIPTION)?.trim().orEmpty()
        if (typed.isEmpty()) return generated
        return "${SecretMasker.sanitize(typed)}\n\n$generated".take(MESSAGE_LIMIT_CHARS)
    }

    /** Null until the build and any selection have finished, so an early tap hands nothing off. */
    fun handoffRequest(): LogHandoffRequest? {
        if (!_state.value.ready) return null
        return LogHandoffRequest(subject, outgoingMessage(), outgoing?.uri)
    }

    fun archiveFileName(): String? = full?.archive?.file?.name

    fun onHandedOff() {
        savedState[KEY_HANDED_OFF] = true
    }

    fun onEntrySelected(name: String) {
        // A left-out entry exists only in the full archive; a kept one is shown as the bytes that will leave.
        val source = if (name in _state.value.leftOut) full else outgoing
        val file = source?.archive?.file ?: return
        viewModelScope.launch {
            val preview = readLogEntryPreview(file, name)
            _events.send(
                if (preview == null) {
                    LogReviewEvent.PreviewUnavailable
                } else {
                    LogReviewEvent.ShowPreview(name, preview.text, preview.partial)
                }
            )
        }
    }

    fun onSaveDocumentChosen(destination: Uri?) {
        val built = full?.archive?.file
        // Not ready while a selection is written: the file on hand may still hold what the user left out.
        val sent = outgoing?.takeIf { _state.value.ready }?.archive?.file
        if (destination == null || built == null || sent == null) return
        viewModelScope.launch {
            if (saveLogArchiveToDocument(sent, destination)) {
                // The copy in the user's document is the delivery; the cache copy is only still needed when
                // another app was handed it before this save.
                if (!handedOff) discardLogArchive(built)
                _events.send(LogReviewEvent.SaveDone)
            } else {
                _events.send(LogReviewEvent.SaveFailed)
            }
        }
    }

    fun onCancel() {
        discardUnlessHandedOff()
        _events.trySend(LogReviewEvent.Finish)
    }

    /** Not called on a configuration change, only when the review is gone for good. */
    override fun onCleared() {
        discardUnlessHandedOff()
        super.onCleared()
    }

    private fun discardUnlessHandedOff() {
        val file = full?.archive?.file ?: return
        if (handedOff) return
        selectionJob?.cancel()
        full = null
        outgoing = null
        // The application scope, because onCleared has already cancelled viewModelScope.
        appScope.launch { discardLogArchive(file) }
    }

    companion object {
        internal const val KEY_HANDED_OFF = "log_review_handed_off"
        internal const val KEY_DESCRIPTION = "log_review_description"
        internal const val KEY_LEFT_OUT = "log_review_left_out"
        internal const val MESSAGE_LIMIT_CHARS = 16_000
    }
}
