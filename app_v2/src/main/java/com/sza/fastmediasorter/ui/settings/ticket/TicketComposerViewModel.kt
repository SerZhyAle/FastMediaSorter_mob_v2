package com.sza.fastmediasorter.ui.settings.ticket

import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.identity.IdentitySignInResult
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import com.sza.fastmediasorter.domain.usecase.feedback.AttachFeedbackLogsUseCase
import com.sza.fastmediasorter.domain.usecase.feedback.ObserveFeedbackFoldersUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.FileTicketUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.GetTicketProjectsUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.GrantTicketDriveAccessUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.ObserveTicketDriveAccountUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.ObserveTicketOutboxUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** S4554: a one-shot message of the composer. */
sealed interface TicketComposerNotice {
    data object Queued : TicketComposerNotice
    data object EmptyDraft : TicketComposerNotice
    data class StageFailed(val reason: String) : TicketComposerNotice

    /** S4765: the Drive consent screen ended with a grant, without one, or could not be shown. */
    data object DriveAccessGranted : TicketComposerNotice
    data object DriveAccessDeclined : TicketComposerNotice
    data object DriveAccessFailed : TicketComposerNotice

    /** S4975: attaching diagnostic logs found no log files or failed to package the archive. */
    data object NoLogs : TicketComposerNotice
    data object LogsFailed : TicketComposerNotice

    /** S5090: outbox resend and draft restoration outcomes. */
    data object Resent : TicketComposerNotice
    data class ResendFailed(val reason: String) : TicketComposerNotice
    data object Restored : TicketComposerNotice
    data class RestoreFailed(val reason: String) : TicketComposerNotice
}

/** S5090: one-shot form content payload when restoring an outbox packet into the composer. */
data class RestoredComposerForm(val token: Long, val text: String, val project: String?)

/** S4554: what the composer shows; [projects] null means `projects.json` is not available. */
data class TicketComposerUiState(
    val attachments: List<TicketAttachmentSource> = emptyList(),
    val projects: List<TicketProject>? = null,
    val projectsLoaded: Boolean = false,
    val busy: Boolean = false,
    val buildingLogs: Boolean = false,
    val logArchiveUri: String? = null,
    val notice: TicketComposerNotice? = null,
    val sentCount: Int = 0,
    /** S4663: the chosen destination; Google Drive is the default on every open. */
    val destination: TicketDestination = TicketDestination.Drive,
    /** S4765: a Drive packet waits only for the consent no worker can ask for. */
    val driveAccessNeeded: Boolean = false,
    /** S5090: one-shot text and project restored from an outbox row. */
    val restoredForm: RestoredComposerForm? = null,
    /** S5361: the Google account behind the Drive destination; null while none is signed in. */
    val driveAccount: String? = null
)

@HiltViewModel
class TicketComposerViewModel @Inject constructor(
    private val fileTicket: FileTicketUseCase,
    private val getProjects: GetTicketProjectsUseCase,
    private val observeOutbox: ObserveTicketOutboxUseCase,
    private val grantAccess: GrantTicketDriveAccessUseCase,
    private val attachFeedbackLogs: AttachFeedbackLogsUseCase,
    observeFolders: ObserveFeedbackFoldersUseCase,
    observeDriveAccount: ObserveTicketDriveAccountUseCase
) : ViewModel() {

    private val mutableState = MutableStateFlow(TicketComposerUiState())
    val state: StateFlow<TicketComposerUiState> = mutableState.asStateFlow()
    private var restoreCounter = 0L

    val outbox: StateFlow<List<TicketOutboxEntry>> = observeOutbox()

    /** S4663: the writable network folders offered next to Drive; the feedback-saved id inside stays that form's. */
    val folders: StateFlow<FeedbackFolderChoice> = observeFolders().stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        FeedbackFolderChoice(),
    )

    init {
        viewModelScope.launch { loadProjects() }
        viewModelScope.launch {
            observeDriveAccount().collect { email -> mutableState.update { it.copy(driveAccount = email) } }
        }
        viewModelScope.launch {
            outbox.collect { rows ->
                val needed = rows.any(TicketOutboxEntry::needsDriveAccess)
                mutableState.update { it.copy(driveAccessNeeded = needed) }
            }
        }
        refresh()
    }

    private suspend fun loadProjects(destination: TicketDestination = mutableState.value.destination) {
        val projects = getProjects(destination)
        mutableState.update { state ->
            if (state.destination == destination) {
                state.copy(projects = projects, projectsLoaded = true)
            } else {
                state
            }
        }
    }

    fun addAttachments(sources: List<TicketAttachmentSource>) {
        mutableState.update { state ->
            state.copy(attachments = (state.attachments + sources).distinctBy { it.uri })
        }
    }

    fun removeAttachment(uri: String) {
        mutableState.update { state ->
            state.copy(
                attachments = state.attachments.filterNot { it.uri == uri },
                logArchiveUri = state.logArchiveUri.takeUnless { it == uri }
            )
        }
    }

    /**
     * S4975: builds the diagnostic archive off the main thread and attaches it as a log entry.
     * Replaces any previously generated archive URI because LogExportHelper removes stale cache
     * archives before writing the new ZIP, so keeping the earlier URI would break staging on Send.
     */
    fun attachLogs() {
        val current = mutableState.value
        if (current.buildingLogs || current.busy) return
        mutableState.update { it.copy(buildingLogs = true) }
        viewModelScope.launch {
            val outcome = runCatching { attachFeedbackLogs() }
            outcome.exceptionOrNull()?.rethrowIfCancellation()
            mutableState.update { state ->
                outcome.fold(
                    onSuccess = { source ->
                        if (source == null) {
                            state.copy(buildingLogs = false, notice = TicketComposerNotice.NoLogs)
                        } else {
                            val kept = state.logArchiveUri
                                ?.let { old -> state.attachments.filterNot { it.uri == old } }
                                ?: state.attachments
                            state.copy(
                                buildingLogs = false,
                                attachments = (kept + source).distinctBy { it.uri },
                                logArchiveUri = source.uri
                            )
                        }
                    },
                    onFailure = {
                        state.copy(buildingLogs = false, notice = TicketComposerNotice.LogsFailed)
                    }
                )
            }
        }
    }

    /** [projectIndex] is the spinner position; 0 is "no project". */
    fun send(text: String, projectIndex: Int) {
        val current = mutableState.value
        if (current.busy || current.buildingLogs) return
        if (text.isBlank() && current.attachments.isEmpty()) {
            mutableState.update { it.copy(notice = TicketComposerNotice.EmptyDraft) }
            return
        }
        val project = current.projects?.getOrNull(projectIndex - 1)?.key
        mutableState.update { it.copy(busy = true) }
        viewModelScope.launch {
            val draft = TicketDraft(
                text = text,
                project = project,
                attachments = current.attachments,
                destination = current.destination,
                origin = TicketOrigin.TICKET
            )
            val staged = fileTicket(draft)
            mutableState.update { state ->
                staged.fold(
                    onSuccess = {
                        state.copy(
                            busy = false,
                            attachments = emptyList(),
                            logArchiveUri = null,
                            notice = TicketComposerNotice.Queued,
                            sentCount = state.sentCount + 1
                        )
                    },
                    onFailure = { error ->
                        val reason = error.message ?: error.javaClass.simpleName
                        state.copy(busy = false, notice = TicketComposerNotice.StageFailed(reason))
                    }
                )
            }
        }
    }

    fun chooseDestination(destination: TicketDestination) {
        if (mutableState.value.destination == destination) return
        mutableState.update { it.copy(destination = destination, projectsLoaded = false) }
        viewModelScope.launch { loadProjects(destination) }
    }

    /** S4765: shows the Drive consent screen; a grant reloads the project list and asks for a delivery pass. */
    fun grantDriveAccess(activity: Activity) {
        if (mutableState.value.busy) return
        mutableState.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = grantAccess(activity)
            Timber.i("Ticket Drive access grant: ${result.javaClass.simpleName}")
            if (result is IdentitySignInResult.Success) {
                loadProjects()
                refresh()
            }
            val notice = when (result) {
                is IdentitySignInResult.Success -> TicketComposerNotice.DriveAccessGranted
                IdentitySignInResult.Cancelled -> TicketComposerNotice.DriveAccessDeclined
                is IdentitySignInResult.Failed -> TicketComposerNotice.DriveAccessFailed
            }
            mutableState.update { it.copy(busy = false, notice = notice) }
        }
    }

    fun refresh() {
        viewModelScope.launch { observeOutbox.refresh() }
    }

    fun discard(packetId: String) {
        viewModelScope.launch { observeOutbox.discard(packetId) }
    }

    /** S5090: restage an existing outbox packet under a fresh packetId and queue delivery. */
    fun resend(packetId: String) {
        if (mutableState.value.busy || mutableState.value.buildingLogs) return
        mutableState.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = observeOutbox.resend(packetId)
            mutableState.update { state ->
                result.fold(
                    onSuccess = { state.copy(busy = false, notice = TicketComposerNotice.Resent) },
                    onFailure = { error ->
                        val reason = error.message ?: error.javaClass.simpleName
                        state.copy(busy = false, notice = TicketComposerNotice.ResendFailed(reason))
                    }
                )
            }
        }
    }

    /** S5090: load text, project, destination and attachments of [packetId] back into the form. */
    fun restore(packetId: String) {
        if (mutableState.value.busy || mutableState.value.buildingLogs) return
        mutableState.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = observeOutbox.restore(packetId)
            mutableState.update { state ->
                result.fold(
                    onSuccess = { draft ->
                        val reloadProjects = mutableState.value.destination != draft.destination
                        state.copy(
                            busy = false,
                            attachments = draft.attachments,
                            logArchiveUri = null,
                            destination = draft.destination,
                            projectsLoaded = if (reloadProjects) false else state.projectsLoaded,
                            restoredForm = RestoredComposerForm(++restoreCounter, draft.text, draft.project),
                            notice = TicketComposerNotice.Restored
                        ).also {
                            if (reloadProjects) launch { loadProjects(draft.destination) }
                        }
                    },
                    onFailure = { error ->
                        val reason = error.message ?: error.javaClass.simpleName
                        state.copy(busy = false, notice = TicketComposerNotice.RestoreFailed(reason))
                    }
                )
            }
        }
    }

    fun consumeRestoredForm() {
        mutableState.update { it.copy(restoredForm = null) }
    }

    fun consumeNotice() {
        mutableState.update { it.copy(notice = null) }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
