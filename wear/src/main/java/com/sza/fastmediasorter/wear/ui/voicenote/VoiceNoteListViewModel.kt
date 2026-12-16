package com.sza.fastmediasorter.wear.ui.voicenote

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.wear.data.db.WearDatabaseResetNotice
import com.sza.fastmediasorter.wear.data.files.WearMediaStoreFileWriter
import com.sza.fastmediasorter.wear.data.repository.WearSendToReceiverCatalogRepository
import com.sza.fastmediasorter.wear.domain.files.WearFileCapabilityPolicy
import com.sza.fastmediasorter.wear.domain.files.WearSendToReceiverFilter
import com.sza.fastmediasorter.wear.domain.model.VoiceNote
import com.sza.fastmediasorter.wear.domain.model.VoiceNoteSendResult
import com.sza.fastmediasorter.wear.domain.model.WearFileOperation
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationKind
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationOutcome
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationResult
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearSendToReceiverEntry
import com.sza.fastmediasorter.wear.domain.repository.VoiceNoteRepository
import com.sza.fastmediasorter.wear.domain.usecase.PerformWearFileOperationUseCase
import com.sza.fastmediasorter.wear.domain.usecase.SendVoiceNoteUseCase
import com.sza.fastmediasorter.wear.ui.browse.WearFileOperationRunState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/** The module's convention for a screen-scoped flow: outlive a rotation, not a departure. */
private const val SUBSCRIPTION_TIMEOUT_MS = 5_000L

/**
 * S1862: the note list as the screen renders it.
 *
 * [isLoading] separates "the store has not answered yet" from "there is nothing here", so the empty
 * invitation is never shown over a list that is about to arrive.
 */
data class VoiceNoteListUiState(
    val notes: List<VoiceNote> = emptyList(),
    val isLoading: Boolean = true,
    val sendingNoteId: Long? = null,
    val lastSendResult: VoiceNoteSendResult? = null,
    /** S2356: set once after a database recovery, cleared as soon as the user has seen it. */
    val resetNotice: WearDatabaseResetNotice.PendingReset? = null,
    /** S2495: the open action menu and what it may offer, or null while no menu is open. */
    val actions: VoiceNoteActions? = null,
    /** S2495: set when a rename left the note's two halves as they were, cleared once reported. */
    val lastRenameFailed: Boolean = false,
    /** FMSAND-5670: open Send to.. receiver picker for the chosen note, or null while closed. */
    val sendTo: VoiceNoteSendTo? = null
)

/**
 * S2495: one note's action menu, resolved before the menu opens.
 *
 * The allowed set is carried rather than asked for during composition because answering it walks the
 * filesystem - the capability policy canonicalises the file's path to decide which storage class it
 * belongs to - and that is not a question a frame may ask.
 */
data class VoiceNoteActions(
    val note: VoiceNote,
    val file: WearMediaFile,
    val allowed: Set<WearFileOperationKind>,
    val receivers: List<WearSendToReceiverEntry> = emptyList()
)

/** Target file and filtered receivers for the voice-note Send to.. picker. */
data class VoiceNoteSendTo(
    val file: WearMediaFile,
    val receivers: List<WearSendToReceiverEntry>
)

/**
 * S1862: every decision about a note goes through here, never through a composable.
 *
 * Delivery itself was settled in phase 02 - this holds no policy of its own. Manual sending is
 * offered under both policies on purpose: under MANUAL it is the only way out, and under AUTOMATIC
 * it is what a user reaches for when a note has been sitting in FAILED.
 */
@HiltViewModel
class VoiceNoteListViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val noteRepository: VoiceNoteRepository,
    private val sendVoiceNote: SendVoiceNoteUseCase,
    private val capabilityPolicy: WearFileCapabilityPolicy,
    private val mediaStoreWriter: WearMediaStoreFileWriter,
    private val performFileOperation: PerformWearFileOperationUseCase,
    private val sendToReceiversRepository: WearSendToReceiverCatalogRepository
) : ViewModel() {

    private val sendingNoteId = MutableStateFlow<Long?>(null)
    private val lastSendResult = MutableStateFlow<VoiceNoteSendResult?>(null)
    private val resetNotice = MutableStateFlow<WearDatabaseResetNotice.PendingReset?>(null)

    private val _operationRun = MutableStateFlow(WearFileOperationRunState())
    val operationRun: StateFlow<WearFileOperationRunState> = _operationRun.asStateFlow()
    private var operationJob: Job? = null

    /**
     * The screen-local UI states held as one value rather than separate flows:
     * `combine` takes five sources and the note list already uses all five.
     */
    private val localState = MutableStateFlow(LocalState())
    private var actionsJob: Job? = null

    private data class LocalState(
        val actions: VoiceNoteActions? = null,
        val renameFailed: Boolean = false,
        val sendTo: VoiceNoteSendTo? = null
    )

    // S2356: read here rather than in the provider that wrote it, because consuming the notice is
    // what marks it seen, and this list is the surface strategic 3.3 chose to show it on. Off the
    // main thread: it is a SharedPreferences read on the path to the first frame.
    init {
        viewModelScope.launch(Dispatchers.IO) {
            val pending = WearDatabaseResetNotice.consumePending(context)
            resetNotice.value = pending
        }
    }

    val uiState: StateFlow<VoiceNoteListUiState> = combine(
        noteRepository.observeNotes(),
        sendingNoteId,
        lastSendResult,
        resetNotice,
        localState
    ) { notes, sending, result, notice, local ->
        VoiceNoteListUiState(
            notes = notes,
            isLoading = false,
            sendingNoteId = sending,
            lastSendResult = result,
            resetNotice = notice,
            actions = local.actions,
            lastRenameFailed = local.renameFailed,
            sendTo = local.sendTo
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        initialValue = VoiceNoteListUiState()
    )

    /**
     * One transfer at a time: the bridge is one link for every note, so a second request started
     * while the first is in flight would queue behind it anyway and leave two rows both claiming to
     * be sending.
     */
    fun send(noteId: Long) {
        if (sendingNoteId.value != null) {
            Timber.i("Ignoring a send for note %d: another transfer is still running", noteId)
            return
        }
        sendingNoteId.value = noteId
        viewModelScope.launch {
            val result = sendVoiceNote(noteId)
            sendingNoteId.value = null
            lastSendResult.value = result
        }
    }

    fun delete(noteId: Long) {
        viewModelScope.launch { noteRepository.delete(noteId) }
    }

    /**
     * S2495: resolves what the shared actions dialog may offer for [note], then opens it.
     *
     * The policy is asked rather than answered here, so a note offers exactly what an ordinary
     * app-owned file offers and cannot drift from it - strategic ADR-2's whole point. Off the main
     * thread because classifying a file canonicalises its path.
     */
    fun openActions(note: VoiceNote) {
        actionsJob?.cancel()
        actionsJob = viewModelScope.launch {
            val (mapped, baseAllowed) = withContext(Dispatchers.IO) {
                val mappedNote = note.toMediaFile()
                val allowedOps =
                    capabilityPolicy.allowedOperations(mappedNote.file, isNetworkSource = false) - WITHHELD_OPERATIONS
                mappedNote to allowedOps
            }
            sendToReceiversRepository.observe().collect { allReceivers ->
                currentCoroutineContext().ensureActive()
                val receivers = WearSendToReceiverFilter.apply(allReceivers, listOf(mapped.file))
                val allowed = if (receivers.isEmpty()) {
                    baseAllowed - WearFileOperationKind.SEND_TO_RECEIVER
                } else {
                    baseAllowed + WearFileOperationKind.SEND_TO_RECEIVER
                }
                localState.update {
                    it.copy(
                        actions = VoiceNoteActions(
                            note = note,
                            file = mapped.file,
                            allowed = allowed,
                            receivers = receivers
                        )
                    )
                }
            }
        }
    }

    fun dismissActions() {
        actionsJob?.cancel()
        localState.update { it.copy(actions = null) }
    }

    /** Closes the actions menu and opens the Send to.. receiver list for the chosen voice note. */
    fun openSendTo(actions: VoiceNoteActions) {
        actionsJob?.cancel()
        val sendTo = actions.receivers.takeIf { it.isNotEmpty() }?.let { receivers ->
            VoiceNoteSendTo(file = actions.file, receivers = receivers)
        }
        localState.update { it.copy(actions = null, sendTo = sendTo) }
    }

    fun dismissSendTo() {
        localState.update { it.copy(sendTo = null) }
    }

    /** Sends [file] to [receiverId] using the shared file-operation runner and surfaces its result dialog. */
    fun sendToReceiver(file: WearMediaFile, receiverId: String) {
        dismissSendTo()
        if (_operationRun.value.running) {
            Timber.i("Ignoring a voice note send-to: another operation is still running")
            return
        }
        operationJob?.cancel()
        operationJob = viewModelScope.launch {
            _operationRun.value = WearFileOperationRunState(
                running = true,
                total = SINGLE_OPERATION_TOTAL
            )
            try {
                performFileOperation(
                    files = listOf(file),
                    operation = WearFileOperation.SendToReceiver(receiverId),
                    isNetworkSource = false
                ).catch { throwable ->
                    Timber.e(throwable, "Voice note send-to operation failed")
                    emit(WearFileOperationResult(file.name, WearFileOperationOutcome.FAILED))
                }.collect { result ->
                    _operationRun.update { current ->
                        current.copy(completed = current.completed + 1, results = current.results + result)
                    }
                }
            } finally {
                finishOperationRun(file)
            }
        }
    }

    private fun finishOperationRun(file: WearMediaFile) {
        _operationRun.update { current ->
            val answered = current.results.map { it.fileName }.toSet()
            val cancelled = if (file.name !in answered) {
                listOf(WearFileOperationResult(file.name, WearFileOperationOutcome.CANCELLED))
            } else {
                emptyList()
            }
            current.copy(running = false, results = current.results + cancelled)
        }
    }

    fun cancelOperation() {
        operationJob?.cancel()
    }

    fun dismissOperationResults() {
        _operationRun.value = WearFileOperationRunState()
    }

    /**
     * S2495: renames both halves of the note, or leaves both as they were.
     *
     * The decision itself lives in [renameVoiceNote], which is where it can be exercised; this only
     * supplies the two collaborators and reports the answer to the screen.
     */
    fun rename(noteId: Long, newName: String) {
        viewModelScope.launch {
            val note = noteRepository.noteById(noteId) ?: return@launch
            val outcome = renameVoiceNote(
                note = note,
                newName = newName,
                renamePublished = { uri, name ->
                    mediaStoreWriter.rename(uri, name) == WearMediaStoreFileWriter.Result.Succeeded
                },
                renamePrivate = { name -> noteRepository.rename(noteId, name) != null }
            )
            if (outcome != VoiceNoteRenameOutcome.SUCCEEDED) {
                Timber.w("Rename of note %d ended as %s; both halves keep the old name", noteId, outcome)
                localState.update { it.copy(renameFailed = true) }
            }
        }
    }

    fun acknowledgeRenameFailure() {
        localState.update { it.copy(renameFailed = false) }
    }

    fun acknowledgeSendResult() {
        lastSendResult.value = null
    }

    /** The record was already cleared on read; this only takes the dialog off the screen. */
    fun acknowledgeResetNotice() {
        resetNotice.value = null
    }

    private companion object {
        const val SINGLE_OPERATION_TOTAL = 1

        /**
         * The operation the policy allows an app-owned file that this screen cannot yet serve.
         *
         * Withheld rather than offered and refused, which is the rule the capability policy already
         * applies to every unavailable action: an entry that ends in a refusal is the trust failure
         * the policy exists to prevent. Moving to the phone needs the send and the source removal
         * sequenced behind one result, which stays owned by the browse screen's operations manager.
         * The four a note offers - Send to.., send to phone, rename, delete - are served here.
         */
        val WITHHELD_OPERATIONS = setOf(WearFileOperationKind.MOVE_TO_PHONE)
    }
}
