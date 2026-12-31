package com.sza.fastmediasorter.ui.settings.ticket

import android.app.Activity
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.identity.IdentitySignInResult
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketLimitException
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketUploadProgress
import com.sza.fastmediasorter.domain.usecase.feedback.AttachFeedbackLogsUseCase
import com.sza.fastmediasorter.domain.usecase.feedback.ObserveFeedbackFoldersUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.FileTicketUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.GetTicketProjectsUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.GrantTicketDriveAccessUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.ObserveTicketDriveAccountUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.ObserveTicketOutboxUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.ResolveTicketDestinationUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/** S4554: a one-shot message of the composer. */
sealed interface TicketComposerNotice {
    data object Queued : TicketComposerNotice
    data object EmptyDraft : TicketComposerNotice
    data class PacketTooLarge(val maxMb: Int, val excessMb: Int) : TicketComposerNotice
    data class TooManyFiles(val maxFiles: Int, val excessFiles: Int) : TicketComposerNotice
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

/** S5555: warning prompt when the draft matches an active or already-filed outbox packet. */
data class DuplicateSendPrompt(
    val token: Long,
    val text: String,
    val projectIndex: Int,
    val existing: TicketOutboxEntry,
)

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
    /** S4663: the chosen destination; the view model starts it at the default of this edition. */
    val destination: TicketDestination = TicketDestination.Drive,
    /** S4765: a Drive packet waits only for the consent no worker can ask for. */
    val driveAccessNeeded: Boolean = false,
    /** S5090: one-shot text and project restored from an outbox row. */
    val restoredForm: RestoredComposerForm? = null,
    /** S5361: the Google account behind the Drive destination; null while none is signed in. */
    val driveAccount: String? = null,
    /** S5555: confirmation prompt before sending a duplicate note. */
    val duplicatePrompt: DuplicateSendPrompt? = null,
    /** S5601: live network availability so queued rows only mention waiting for network when offline. */
    val networkAvailable: Boolean = true,
    /** Persistent refusal banner for actionable form failures; cleared when the user modifies the draft. */
    val formError: TicketComposerNotice? = null,
    val lastProjectKey: String? = null,
)

@Suppress("LongParameterList") // One form over the outbox, two sign-ins, the folder list and the network state.
@HiltViewModel
class TicketComposerViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fileTicket: FileTicketUseCase,
    private val getProjects: GetTicketProjectsUseCase,
    private val observeOutbox: ObserveTicketOutboxUseCase,
    private val grantAccess: GrantTicketDriveAccessUseCase,
    private val attachFeedbackLogs: AttachFeedbackLogsUseCase,
    private val observeFolders: ObserveFeedbackFoldersUseCase,
    private val observeDriveAccount: ObserveTicketDriveAccountUseCase,
    private val resolveDestination: ResolveTicketDestinationUseCase,
    private val networkStateMonitor: NetworkStateMonitor,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val mutableState = MutableStateFlow(
        TicketComposerUiState(destination = resolveDestination.offeredOrDefault(null)),
    )
    val state: StateFlow<TicketComposerUiState> = mutableState.asStateFlow()

    // The first read of a preferences file waits for its load from disk, so it leaves the main thread.
    private val lastProjectRestore: Job = viewModelScope.launch {
        val key = withContext(ioDispatcher) { prefs.getString(KEY_LAST_PROJECT, null) }
        mutableState.update { it.copy(lastProjectKey = key) }
    }
    private var restoreCounter = 0L
    private var duplicateCounter = 0L
    private var userSelectedDestination = false
    private val foldersState = MutableStateFlow<FeedbackFolderChoice?>(null)

    /** FMSAND-5828: false where the edition cannot see the computer's Drive inbox, so the form never names it. */
    val driveOffered: Boolean get() = resolveDestination.driveOffered

    val outbox: StateFlow<List<TicketOutboxEntry>> = observeOutbox()
    val uploadProgress: StateFlow<TicketUploadProgress?> = observeOutbox.uploadProgress()

    /** S4663: the writable network folders offered next to Drive; the feedback-saved id inside stays that form's. */
    val folders: StateFlow<FeedbackFolderChoice> = foldersState
        .map { it ?: FeedbackFolderChoice() }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            FeedbackFolderChoice(),
        )

    init {
        viewModelScope.launch {
            var wasDirectReady = false
            observeFolders().collect { choice ->
                foldersState.value = choice
                val becameReady = choice.directReady && !wasDirectReady
                wasDirectReady = choice.directReady
                if (becameReady) {
                    if (mutableState.value.destination == TicketDestination.ExchangeDirect &&
                        mutableState.value.projects == null
                    ) {
                        launch { loadProjects(TicketDestination.ExchangeDirect) }
                    }
                    if (hasWaitingDirectEntry()) {
                        observeOutbox.refresh()
                    }
                }
            }
        }
        viewModelScope.launch { initializeDestination() }
        viewModelScope.launch {
            observeDriveAccount().collect { email -> mutableState.update { it.copy(driveAccount = email) } }
        }
        viewModelScope.launch {
            outbox.collect { rows ->
                val needed = driveOffered && rows.any(TicketOutboxEntry::needsDriveAccess)
                mutableState.update { it.copy(driveAccessNeeded = needed) }
            }
        }
        networkStateMonitor.ensureMonitoring()
        viewModelScope.launch {
            var wasOnline = networkStateMonitor.internetAvailable.value
            networkStateMonitor.internetAvailable.collect { online ->
                mutableState.update { it.copy(networkAvailable = online) }
                val becameOnline = online && !wasOnline
                wasOnline = online
                if (becameOnline && hasPendingUploadEntry()) {
                    launchDeliveryPass()
                }
            }
        }
        refresh()
    }

    private suspend fun initializeDestination() {
        val saved = observeOutbox.lastDestination()
        val choice = foldersState.filterNotNull().first()
        val driveAccount = observeDriveAccount().first()
        if (userSelectedDestination) return
        val initial = resolveDestination(saved, choice, driveAccount)
        mutableState.update { state ->
            if (state.destination == initial) state else state.copy(destination = initial, projectsLoaded = false)
        }
        loadProjects(initial)
    }

    private suspend fun loadProjects(destination: TicketDestination = mutableState.value.destination) {
        val projects = getProjects(destination)
        // The picker selects the remembered project once, when the list binds.
        lastProjectRestore.join()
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
            state.copy(
                attachments = (state.attachments + sources).distinctBy { it.uri },
                formError = null,
            )
        }
    }

    fun removeAttachment(uri: String) {
        mutableState.update { state ->
            state.copy(
                attachments = state.attachments.filterNot { it.uri == uri },
                logArchiveUri = state.logArchiveUri.takeUnless { it == uri },
                formError = null,
            )
        }
    }

    fun onDraftTextChanged() {
        if (mutableState.value.formError != null) {
            mutableState.update { it.copy(formError = null) }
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
        mutableState.update { it.copy(buildingLogs = true, formError = null) }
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

    fun onProjectSelected(projectIndex: Int) {
        val current = mutableState.value
        if (!current.projectsLoaded) return
        val key = current.projects?.getOrNull(projectIndex - 1)?.key
        if (key == current.lastProjectKey) return
        saveLastProject(key)
        mutableState.update { it.copy(lastProjectKey = key) }
    }

    private fun saveLastProject(projectKey: String?) {
        prefs.edit().apply {
            if (projectKey != null) putString(KEY_LAST_PROJECT, projectKey) else remove(KEY_LAST_PROJECT)
        }.apply()
    }

    /** [projectIndex] is the spinner position; 0 is "no project". */
    fun send(text: String, projectIndex: Int, allowDuplicate: Boolean = false) {
        val current = mutableState.value
        if (current.busy || current.buildingLogs) return
        if (text.isBlank() && current.attachments.isEmpty()) {
            mutableState.update {
                it.copy(notice = TicketComposerNotice.EmptyDraft, formError = TicketComposerNotice.EmptyDraft)
            }
            return
        }
        val project = current.projects?.getOrNull(projectIndex - 1)?.key
        mutableState.update { it.copy(busy = true, duplicatePrompt = null, formError = null) }
        viewModelScope.launch {
            val draft = TicketDraft(
                text = text,
                project = project,
                attachments = current.attachments,
                destination = current.destination,
                origin = TicketOrigin.TICKET
            )
            if (!allowDuplicate) {
                val duplicate = observeOutbox.findDuplicate(draft)
                if (duplicate != null) {
                    mutableState.update { state ->
                        state.copy(
                            busy = false,
                            duplicatePrompt = DuplicateSendPrompt(++duplicateCounter, text, projectIndex, duplicate),
                        )
                    }
                    return@launch
                }
            }
            val staged = fileTicket(draft)
            if (staged.isSuccess) {
                observeOutbox.saveLastDestination(current.destination)
                saveLastProject(project)
            }
            mutableState.update { state ->
                staged.fold(
                    onSuccess = {
                        state.copy(
                            busy = false,
                            attachments = emptyList(),
                            logArchiveUri = null,
                            notice = TicketComposerNotice.Queued,
                            formError = null,
                            sentCount = state.sentCount + 1
                        )
                    },
                    onFailure = { error ->
                        val failure = stageFailureNotice(error)
                        state.copy(busy = false, notice = failure, formError = failure)
                    }
                )
            }
            if (staged.isSuccess) {
                launchDeliveryPass()
            }
        }
    }

    fun confirmDuplicateSend() {
        val prompt = mutableState.value.duplicatePrompt ?: return
        mutableState.update { it.copy(duplicatePrompt = null) }
        send(prompt.text, prompt.projectIndex, allowDuplicate = true)
    }

    fun dismissDuplicatePrompt() {
        mutableState.update { it.copy(duplicatePrompt = null) }
    }

    /** S5555: refreshes delivery and verdicts automatically while the composer stays open with active rows. */
    suspend fun pollActiveOutbox(
        verdictIntervalMs: Long = VERDICT_POLL_INTERVAL_MS,
        waitingIntervalMs: Long = WAITING_POLL_INTERVAL_MS,
        queuedIntervalMs: Long = QUEUED_POLL_INTERVAL_MS,
    ) {
        while (true) {
            val active = outbox.first { rows -> rows.any(::needsForegroundPoll) }
            val intervalMs = when {
                active.any { it.state == TicketOutboxState.QUEUED } -> queuedIntervalMs
                active.any { it.isAwaitingVerdict } -> verdictIntervalMs
                else -> waitingIntervalMs
            }
            delay(intervalMs)
            if (outbox.value.any(::needsForegroundPoll)) {
                observeOutbox.pollInFlight()
            }
        }
    }

    /** Re-queries the exchange directory while the form stays open with a configured exchange account. */
    suspend fun pollDirectChannel(intervalMs: Long = DIRECT_CHANNEL_POLL_INTERVAL_MS) {
        while (true) {
            foldersState.filterNotNull().first { it.directConfigured }
            delay(intervalMs)
            if (foldersState.value?.directConfigured == true) {
                observeFolders.refreshDirectStatus()
            }
        }
    }

    private fun hasWaitingDirectEntry(): Boolean = outbox.value.any { entry ->
        entry.destination == TicketDestination.ExchangeDirect &&
            entry.state == TicketOutboxState.WAITING &&
            !entry.isUserBlocked
    }

    private fun hasPendingUploadEntry(): Boolean = outbox.value.any { entry ->
        entry.state == TicketOutboxState.QUEUED ||
            (entry.state == TicketOutboxState.WAITING && !entry.isUserBlocked)
    }

    private fun launchDeliveryPass() {
        viewModelScope.launch {
            runCatching { observeOutbox.deliverQueued() }.onFailure { it.rethrowIfCancellation() }
        }
    }

    private fun needsForegroundPoll(entry: TicketOutboxEntry): Boolean =
        entry.state == TicketOutboxState.QUEUED ||
            entry.isAwaitingVerdict ||
            (entry.state == TicketOutboxState.WAITING && !entry.isUserBlocked)

    fun chooseDestination(destination: TicketDestination) {
        userSelectedDestination = true
        viewModelScope.launch { observeOutbox.saveLastDestination(destination) }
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
        viewModelScope.launch {
            observeFolders.refreshDirectStatus()
            observeOutbox.refresh()
        }
    }

    fun discard(packetId: String) {
        viewModelScope.launch { observeOutbox.discard(packetId) }
    }

    fun discardAll(packetIds: List<String>) {
        viewModelScope.launch { observeOutbox.discardAll(packetIds) }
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
                        val notice = when (error) {
                            is TicketPacketLimitException.TooLarge ->
                                TicketComposerNotice.PacketTooLarge(error.maxMb, error.excessMb)
                            is TicketPacketLimitException.TooManyFiles ->
                                TicketComposerNotice.TooManyFiles(error.maxFiles, error.excessFiles)
                            else -> TicketComposerNotice.ResendFailed(error.message ?: error.javaClass.simpleName)
                        }
                        state.copy(busy = false, notice = notice)
                    }
                )
            }
            if (result.isSuccess) {
                launchDeliveryPass()
            }
        }
    }

    /** S5090: load text, project, destination and attachments of [packetId] back into the form. */
    fun restore(packetId: String) {
        if (mutableState.value.busy || mutableState.value.buildingLogs) return
        mutableState.update { it.copy(busy = true, formError = null) }
        viewModelScope.launch {
            val result = observeOutbox.restore(packetId)
            mutableState.update { state ->
                result.fold(
                    onSuccess = { draft ->
                        userSelectedDestination = true
                        val destination = resolveDestination.offeredOrDefault(draft.destination)
                        val reloadProjects = mutableState.value.destination != destination
                        state.copy(
                            busy = false,
                            attachments = draft.attachments,
                            logArchiveUri = null,
                            destination = destination,
                            projectsLoaded = if (reloadProjects) false else state.projectsLoaded,
                            restoredForm = RestoredComposerForm(++restoreCounter, draft.text, draft.project),
                            notice = TicketComposerNotice.Restored
                        ).also {
                            if (reloadProjects) launch { loadProjects(destination) }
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

    private fun stageFailureNotice(error: Throwable): TicketComposerNotice = when (error) {
        is TicketPacketLimitException.TooLarge ->
            TicketComposerNotice.PacketTooLarge(error.maxMb, error.excessMb)
        is TicketPacketLimitException.TooManyFiles ->
            TicketComposerNotice.TooManyFiles(error.maxFiles, error.excessFiles)
        else -> TicketComposerNotice.StageFailed(error.message ?: error.javaClass.simpleName)
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val VERDICT_POLL_INTERVAL_MS = 5_000L
        const val WAITING_POLL_INTERVAL_MS = 10_000L
        const val QUEUED_POLL_INTERVAL_MS = 3_000L
        const val DIRECT_CHANNEL_POLL_INTERVAL_MS = 15_000L
        const val PREFS_NAME = "ticket_composer_prefs"
        const val KEY_LAST_PROJECT = "last_project_key"
    }
}
