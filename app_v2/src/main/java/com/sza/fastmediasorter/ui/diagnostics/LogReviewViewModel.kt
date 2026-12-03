package com.sza.fastmediasorter.ui.diagnostics

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.logging.LogArchive
import com.sza.fastmediasorter.core.logging.LogArchiveEntry
import com.sza.fastmediasorter.core.security.SecretMasker
import com.sza.fastmediasorter.domain.usecase.diagnostics.BuildLogArchiveUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.DiscardLogArchiveUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.LogArchiveBuildResult
import com.sza.fastmediasorter.domain.usecase.diagnostics.ReadLogEntryPreviewUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.SaveLogArchiveToDocumentUseCase
import com.sza.fastmediasorter.ui.diagnostics.helpers.LogHandoffRequest
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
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
)

sealed interface LogReviewEvent {
    data object NoLogs : LogReviewEvent
    data object Finish : LogReviewEvent
    data class ShowPreview(val title: String, val text: String, val partial: Boolean) : LogReviewEvent
    data object PreviewUnavailable : LogReviewEvent
    data object SaveDone : LogReviewEvent
    data object SaveFailed : LogReviewEvent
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
    @ApplicationScope private val appScope: CoroutineScope,
) : ViewModel() {

    private val _state = MutableStateFlow(LogReviewUiState())
    val state: StateFlow<LogReviewUiState> = _state.asStateFlow()

    private val _events = Channel<LogReviewEvent>(Channel.BUFFERED)
    val events: Flow<LogReviewEvent> = _events.receiveAsFlow()

    private var archive: LogArchive? = null
    private var attachment: Uri? = null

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
                archive = result.archive
                attachment = result.uri
                _state.value = LogReviewUiState(
                    loading = false,
                    archiveName = result.archive.file.name,
                    archiveBytes = result.archive.file.length(),
                    entries = result.archive.entries,
                    message = composeMessage(includeFallback = false),
                )
            }
            LogArchiveBuildResult.NoLogs -> _events.send(LogReviewEvent.NoLogs)
            LogArchiveBuildResult.Failed -> _state.value = LogReviewUiState(
                loading = false,
                message = composeMessage(includeFallback = true),
                buildFailed = true,
            )
        }
    }

    /** The message carries error text and, on a failed build, crash text: it is masked like the logs are. */
    private fun composeMessage(includeFallback: Boolean): String {
        val raw = if (includeFallback && !fallbackText.isNullOrBlank()) "$body\n\n$fallbackText" else body
        return SecretMasker.sanitize(raw).take(MESSAGE_LIMIT_CHARS)
    }

    /** Null until the build has finished, so an early tap hands nothing off. */
    fun handoffRequest(): LogHandoffRequest? {
        val current = _state.value
        if (current.loading) return null
        return LogHandoffRequest(subject, current.message, attachment)
    }

    fun archiveFileName(): String? = archive?.file?.name

    fun onHandedOff() {
        savedState[KEY_HANDED_OFF] = true
    }

    fun onEntrySelected(name: String) {
        val file = archive?.file ?: return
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
        val file = archive?.file ?: return
        if (destination == null) return
        viewModelScope.launch {
            if (saveLogArchiveToDocument(file, destination)) {
                // The copy in the user's document is the delivery; the cache copy is only still needed when
                // another app was handed it before this save.
                if (!handedOff) discardLogArchive(file)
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
        val file = archive?.file ?: return
        if (handedOff) return
        archive = null
        // The application scope, because onCleared has already cancelled viewModelScope.
        appScope.launch { discardLogArchive(file) }
    }

    companion object {
        internal const val KEY_HANDED_OFF = "log_review_handed_off"
        internal const val MESSAGE_LIMIT_CHARS = 16_000
    }
}
