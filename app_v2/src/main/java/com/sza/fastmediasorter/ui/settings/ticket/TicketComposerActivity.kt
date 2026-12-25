package com.sza.fastmediasorter.ui.settings.ticket

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.theme.ColorThemePrefs
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.databinding.ActivityTicketComposerBinding
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus
import com.sza.fastmediasorter.domain.ticket.TicketUploadProgress
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.helpers.DraftExitConfirmManager
import com.sza.fastmediasorter.ui.common.widget.ButtonWidthReserver
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketAttachmentPickerManager
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketDestinationPickerManager
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketRefusalTextManager
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketVoiceRecordManager
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.setOnClickListenerDebounced
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * S4554: files a ticket into the SZA ticket inbox of the owner's computer (INBOX-PACKET v1).
 *
 * S4914: a full-screen form instead of the dialog it was - the floating window cut the rows short on
 * a phone. The composer and this phone's outbox with each packet's state share the screen, and Close
 * with Send stay pinned under them. The work lives in [TicketComposerViewModel] and the helpers; this
 * class only wires views and activity results.
 */
@AndroidEntryPoint
class TicketComposerActivity : AppCompatActivity() {

    @Inject
    lateinit var voice: TicketVoiceRecordManager

    private val viewModel: TicketComposerViewModel by viewModels()

    private lateinit var binding: ActivityTicketComposerBinding
    private var voiceJob: Job? = null
    private var attachmentsAdapter: TicketRowAdapter? = null
    private var outboxAdapter: TicketRowAdapter? = null
    private var finishedPacketIds: List<String> = emptyList()
    private var destinationPicker: TicketDestinationPickerManager? = null
    private var shownProjects: List<TicketProject>? = null
    private var projectsBound = false
    private var shownDestinations: FeedbackFolderChoice? = null
    private var handledSends = 0
    private var handledRestoreToken = 0L
    private var handledDuplicateToken = 0L
    private var pendingRestoredProject: String? = null
    private var hasPendingRestoredProject = false
    private var currentUpload: TicketUploadProgress? = null
    private var renderedNetworkAvailable = true

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        val picker = TicketAttachmentPickerManager(this)
        lifecycleScope.launch { viewModel.addAttachments(picker.resolve(uris)) }
    }

    private val askMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startVoice() else snack(getString(R.string.ticket_inbox_voice_failed))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ColorThemePrefs.applyThemeOverlay(this)
        binding = ActivityTicketComposerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsetPadding()
        liftActionsAboveKeyboard()

        val form = binding.composer
        form.btnTicketVoice.isVisible = voice.isAvailable()
        ButtonWidthReserver.reserveForStrings(form.btnTicketVoice, R.string.ticket_inbox_voice_caption, R.string.stop)
        form.btnTicketVoice.setOnClickListener { toggleVoice() }
        form.btnTicketAttach.setOnClickListener { pickFiles.launch(arrayOf("*/*")) }
        form.btnTicketAttachLogs.setOnClickListener { viewModel.attachLogs() }
        form.etTicketText.doAfterTextChanged { viewModel.onDraftTextChanged() }
        val exit = DraftExitConfirmManager(this, ::hasDraft)
        exit.interceptBack()
        binding.ticketToolbar.setNavigationOnClickListener { exit.leave() }
        binding.btnTicketClose.setOnClickListener { exit.leave() }
        // A recreation must not read an earlier send as a new one and clear the text typed since.
        handledSends = viewModel.state.value.sentCount
        binding.btnTicketSend.setOnClickListener { sendDraft() }
        binding.outbox.btnTicketRefresh.setOnClickListener { viewModel.refresh() }
        binding.outbox.btnTicketClearHistory.setOnClickListener { confirmClearHistory() }
        binding.outbox.btnTicketGrantDrive.setOnClickListener { viewModel.grantDriveAccess(this) }
        bindHelpEntry()

        val attachments = TicketRowAdapter { row -> viewModel.removeAttachment(row.id) }
        attachmentsAdapter = attachments
        form.listTicketAttachments.layoutManager = LinearLayoutManager(this)
        form.listTicketAttachments.adapter = attachments
        val outbox = TicketRowAdapter(
            onRemove = { row -> viewModel.discard(row.id) },
            onRetry = { row -> viewModel.resend(row.id) },
            onOpen = { row -> confirmOrRestore(row.id) }
        )
        outboxAdapter = outbox
        binding.outbox.listTicketOutbox.layoutManager = LinearLayoutManager(this)
        binding.outbox.listTicketOutbox.adapter = outbox

        destinationPicker = TicketDestinationPickerManager(
            binding.target.ticketDestinationRow,
            binding.target.spinnerTicketDestination,
            binding.target.tvTicketDestinationAddHint,
            binding.target.tvTicketDirectStatus,
            viewModel.driveOffered,
            viewModel::chooseDestination,
        )

        collectOnLifecycle(viewModel.state, block = ::render)
        collectOnLifecycle(viewModel.outbox, block = ::renderOutbox)
        collectOnLifecycle(viewModel.folders, block = ::renderDestinations)
        collectOnLifecycle(viewModel.uploadProgress, block = ::renderUploadProgress)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.pollActiveOutbox() }
                launch { viewModel.pollDirectChannel() }
            }
        }
    }

    override fun onDestroy() {
        voiceJob?.cancel()
        if (::voice.isInitialized) voice.release()
        binding.composer.listTicketAttachments.adapter = null
        binding.outbox.listTicketOutbox.adapter = null
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val handled = when (keyCode) {
            KeyEvent.KEYCODE_F1 -> HelpOpenManager.openIfPresent(this, HELP_SURFACE_ID, null)
            KeyEvent.KEYCODE_DPAD_DOWN -> enterActionPairAtClose()
            else -> false
        }
        return handled || super.onKeyDown(keyCode, event)
    }

    /**
     * Edge to edge, the window no longer resizes for the keyboard on API 30+, so the root's system-bar
     * padding leaves Close and Send under the keyboard and a tap on them reaches a key. The pair rises by
     * the part of the keyboard the navigation-bar padding does not already cover; the scrolling body
     * above it shrinks to match.
     */
    private fun liftActionsAboveKeyboard() {
        val actions = binding.ticketActions
        val basePadding = actions.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(actions) { view, insets ->
            view.updatePadding(bottom = basePadding + keyboardOverlap(insets))
            insets
        }
    }

    private fun keyboardOverlap(insets: WindowInsetsCompat): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            (keyboard - bars).coerceAtLeast(0)
        } else {
            0
        }

    /**
     * Leaving the form downward, the geometric search picks Send: it sits under the trailing remove
     * icon of the last row, and Close is not under it. Entering the pair at Close keeps the order
     * Close -> Send that the focus chain of the form promises.
     */
    private fun enterActionPairAtClose(): Boolean {
        val focused = currentFocus
        val leavesIntoSend = focused != null &&
            focused !== binding.btnTicketClose &&
            focused.focusSearch(View.FOCUS_DOWN) === binding.btnTicketSend
        return leavesIntoSend && binding.btnTicketClose.requestFocus()
    }

    /** F1 and the "?" button both resolve [HELP_SURFACE_ID], so they give one answer. */
    private fun bindHelpEntry() {
        val button = binding.ticketHelp.root
        button.isVisible = HelpOpenManager.hasHelp(this, HELP_SURFACE_ID)
        button.setOnClickListenerDebounced { HelpOpenManager.openIfPresent(this, HELP_SURFACE_ID, null) }
    }

    private fun render(state: TicketComposerUiState) {
        val form = binding.composer
        attachmentsAdapter?.submitList(
            state.attachments.map { source ->
                TicketRow(
                    id = source.uri,
                    title = source.displayName,
                    subtitle = source.logArchiveSubtitle(this),
                    removeLabel = getString(R.string.ticket_inbox_remove_attachment, source.displayName)
                )
            }
        )
        if (state.projectsLoaded && (!projectsBound || shownProjects !== state.projects)) {
            bindProjects(state.projects)
        }
        updateProjectsHint(state, shownDestinations)
        renderDriveAccount(state)
        destinationPicker?.render(shownDestinations ?: FeedbackFolderChoice(), state.destination)
        if (renderedNetworkAvailable != state.networkAvailable) {
            renderedNetworkAvailable = state.networkAvailable
            renderOutbox(viewModel.outbox.value)
        }
        val errorText = state.formError?.let(::noticeMessage)
        form.tvTicketFormError.text = errorText
        form.tvTicketFormError.isVisible = errorText != null
        val working = state.busy || state.buildingLogs
        updateProgressVisibility(state)
        form.btnTicketAttachLogs.isEnabled = !working
        binding.btnTicketSend.isEnabled = !working
        binding.outbox.btnTicketGrantDrive.isVisible = state.driveAccessNeeded
        binding.outbox.btnTicketGrantDrive.isEnabled = !state.busy
        if (state.sentCount != handledSends) {
            handledSends = state.sentCount
            form.etTicketText.text = null
            hideKeyboard()
        }
        state.restoredForm?.let(::applyRestoredForm)
        state.duplicatePrompt?.let(::showDuplicatePrompt)
        state.notice?.let(::showNotice)
    }

    private fun renderUploadProgress(progress: TicketUploadProgress?) {
        currentUpload = progress
        updateProgressVisibility(viewModel.state.value)
        renderOutbox(viewModel.outbox.value)
    }

    private fun updateProgressVisibility(state: TicketComposerUiState) {
        val working = state.busy || state.buildingLogs
        binding.outbox.progressTicket.isVisible = working || !state.projectsLoaded || currentUpload != null
    }

    private fun showDuplicatePrompt(prompt: DuplicateSendPrompt) {
        if (prompt.token == handledDuplicateToken) return
        handledDuplicateToken = prompt.token
        val isFiled = prompt.existing.state == TicketOutboxState.PROCESSED
        val titleRes = if (isFiled) {
            R.string.ticket_inbox_duplicate_filed_title
        } else {
            R.string.ticket_inbox_duplicate_pending_title
        }
        val message = if (isFiled) {
            val tickets = TicketRefusalTextManager(this).formatTicketList(
                prompt.existing.tickets,
                prompt.existing.project,
                shownProjects,
            )
            getString(R.string.ticket_inbox_duplicate_filed_message, tickets)
        } else {
            getString(R.string.ticket_inbox_duplicate_pending_message)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setMessage(message)
            .setPositiveButton(R.string.ticket_inbox_duplicate_send_anyway) { _, _ ->
                viewModel.confirmDuplicateSend()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> viewModel.dismissDuplicatePrompt() }
            .setOnCancelListener { viewModel.dismissDuplicatePrompt() }
            .showBoundTo(this)
    }

    private fun renderDriveAccount(state: TicketComposerUiState) {
        val account = binding.target.tvTicketDriveAccount
        account.isVisible = state.destination == TicketDestination.Drive
        account.text = state.driveAccount?.let { getString(R.string.ticket_inbox_account, it) }
            ?: getString(R.string.ticket_inbox_account_none)
    }

    private fun applyRestoredForm(restored: RestoredComposerForm) {
        if (restored.token != handledRestoreToken) {
            handledRestoreToken = restored.token
            binding.composer.etTicketText.setText(restored.text)
            binding.composer.etTicketText.setSelection(restored.text.length)
            if (projectsBound) {
                selectProjectKey(restored.project)
            } else {
                pendingRestoredProject = restored.project
                hasPendingRestoredProject = true
            }
        }
        viewModel.consumeRestoredForm()
    }

    private fun showNotice(notice: TicketComposerNotice) {
        if (notice != viewModel.state.value.formError) {
            snack(noticeMessage(notice))
        }
        viewModel.consumeNotice()
    }

    private fun noticeMessage(notice: TicketComposerNotice): String = when (notice) {
        TicketComposerNotice.Queued -> getString(R.string.ticket_inbox_queued_notice)
        TicketComposerNotice.EmptyDraft -> getString(R.string.ticket_inbox_empty_draft)
        is TicketComposerNotice.PacketTooLarge ->
            getString(R.string.ticket_inbox_too_large, notice.maxMb, notice.excessMb)
        is TicketComposerNotice.TooManyFiles ->
            getString(R.string.ticket_inbox_too_many_files, notice.maxFiles, notice.excessFiles)
        is TicketComposerNotice.StageFailed -> getString(R.string.ticket_inbox_stage_failed, notice.reason)
        TicketComposerNotice.DriveAccessGranted -> getString(R.string.ticket_inbox_drive_access_granted)
        TicketComposerNotice.DriveAccessDeclined -> getString(R.string.ticket_inbox_drive_access_declined)
        TicketComposerNotice.DriveAccessFailed -> getString(R.string.ticket_inbox_drive_access_failed)
        TicketComposerNotice.NoLogs -> getString(R.string.feedback_no_logs)
        TicketComposerNotice.LogsFailed -> getString(R.string.feedback_logs_failed)
        TicketComposerNotice.Resent -> getString(R.string.ticket_inbox_resent_notice)
        is TicketComposerNotice.ResendFailed -> getString(R.string.ticket_inbox_resend_failed, notice.reason)
        TicketComposerNotice.Restored -> getString(R.string.ticket_inbox_restored_notice)
        is TicketComposerNotice.RestoreFailed -> getString(R.string.ticket_inbox_restore_failed, notice.reason)
    }

    private fun renderDestinations(choice: FeedbackFolderChoice) {
        shownDestinations = choice
        val state = viewModel.state.value
        updateProjectsHint(state, choice)
        destinationPicker?.render(choice, state.destination)
    }

    private fun updateProjectsHint(state: TicketComposerUiState, choice: FeedbackFolderChoice?) {
        val directUnready = state.destination == TicketDestination.ExchangeDirect &&
            choice?.directStatus !is TicketDirectChannelStatus.Ready
        binding.target.tvTicketProjectsHint.isVisible =
            state.projectsLoaded && state.projects == null && !directUnready
    }

    private fun hideKeyboard() {
        val target = currentFocus ?: binding.composer.etTicketText
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(target.windowToken, 0)
        binding.composer.etTicketText.clearFocus()
    }

    private fun bindProjects(projects: List<TicketProject>?) {
        shownProjects = projects
        projectsBound = true
        val labels = listOf(getString(R.string.ticket_inbox_project_none)) +
            TicketDestinationPickerManager.formatProjectLabels(projects.orEmpty())
        binding.target.spinnerTicketProject.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        binding.target.spinnerTicketProject.isEnabled = !projects.isNullOrEmpty()
        if (hasPendingRestoredProject) {
            selectProjectKey(pendingRestoredProject)
            pendingRestoredProject = null
            hasPendingRestoredProject = false
        } else {
            selectProjectKey(viewModel.state.value.lastProjectKey)
        }
        binding.target.spinnerTicketProject.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: android.view.View?,
                    position: Int,
                    id: Long,
                ) {
                    viewModel.onProjectSelected(position)
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            }
        renderOutbox(viewModel.outbox.value)
    }

    private fun selectProjectKey(projectKey: String?) {
        val index = if (projectKey == null) {
            0
        } else {
            val found = shownProjects?.indexOfFirst { it.key == projectKey } ?: -1
            if (found >= 0) found + 1 else 0
        }
        binding.target.spinnerTicketProject.setSelection(index, false)
    }

    private fun hasDraft(): Boolean =
        !binding.composer.etTicketText.text.isNullOrBlank() ||
            viewModel.state.value.attachments.isNotEmpty() ||
            voice.isRecording

    private fun confirmOrRestore(packetId: String) {
        if (!hasDraft()) {
            viewModel.restore(packetId)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ticket_inbox_restore_confirm_title)
            .setMessage(R.string.ticket_inbox_restore_confirm_message)
            .setPositiveButton(R.string.ticket_inbox_restore_confirm_action) { _, _ -> viewModel.restore(packetId) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this)
    }

    private fun confirmClearHistory() {
        val ids = finishedPacketIds
        if (ids.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ticket_inbox_clear_history_title)
            .setMessage(getString(R.string.ticket_inbox_clear_history_message, ids.size))
            .setPositiveButton(R.string.ticket_inbox_clear_history_action) { _, _ -> viewModel.discardAll(ids) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this)
    }

    private fun renderOutbox(all: List<TicketOutboxEntry>) {
        // S4663: a feedback form's folder-bound packet stays that form's to show; whatever this
        // composer filed - Drive or a folder - is listed here with its state.
        val entries = all.filter { it.destination == TicketDestination.Drive || it.origin == TicketOrigin.TICKET }
        binding.outbox.tvTicketOutboxEmpty.isVisible = entries.isEmpty()
        // Only finished packets are history; queued, waiting and in-flight ones still carry undelivered work.
        finishedPacketIds = entries.filter { it.isFinished }.map { it.packetId }
        binding.outbox.btnTicketClearHistory.isVisible = finishedPacketIds.isNotEmpty()
        outboxAdapter?.submitList(
            entries.map { entry ->
                val destination = when (val dest = entry.destination) {
                    is TicketDestination.Folder ->
                        shownDestinations?.folders?.firstOrNull { it.resourceId == dest.resourceId }?.name
                    TicketDestination.ExchangeDirect ->
                        TicketDestinationPickerManager.formatDirectLabel(
                            shownDestinations?.directReceiverNames.orEmpty(),
                            getString(R.string.ticket_inbox_destination_exchange_direct),
                        ) { name -> getString(R.string.ticket_inbox_destination_exchange_direct_named, name) }
                    TicketDestination.Drive -> null
                }
                val projectLabel = entry.project?.let {
                    TicketRefusalTextManager.projectDisplayName(it, shownProjects)
                }
                val title = listOfNotNull(destination, projectLabel, entry.title.ifBlank { null })
                    .joinToString(" - ")
                // A resent copy keeps its destination, so without the Drive route it could only wait again.
                val routeOffered = viewModel.driveOffered || entry.destination != TicketDestination.Drive
                val showRetry = routeOffered &&
                    entry.state == TicketOutboxState.FAILED &&
                    !TicketRefusalTextManager.isAlreadyFiled(entry.failure)
                TicketRow(
                    id = entry.packetId,
                    title = title.ifBlank { entry.packetId },
                    subtitle = stateLine(entry),
                    removeLabel = getString(R.string.ticket_inbox_discard),
                    retryLabel = if (showRetry) {
                        getString(R.string.ticket_inbox_resend)
                    } else {
                        null
                    },
                    restoreLabel = getString(R.string.ticket_inbox_restore)
                )
            }
        )
    }

    private fun stateLine(entry: TicketOutboxEntry): String =
        TicketRefusalTextManager(this).stateLine(
            entry = entry,
            upload = currentUpload,
            projects = shownProjects,
            networkAvailable = viewModel.state.value.networkAvailable,
        )

    private fun sendDraft() {
        if (voiceJob?.isActive == true) return
        val form = binding.composer
        val text = form.etTicketText.text?.toString().orEmpty()
        val projectIndex = binding.target.spinnerTicketProject.selectedItemPosition
        if (!voice.isRecording) {
            viewModel.send(text, projectIndex)
            return
        }
        voiceJob = lifecycleScope.launch {
            val file = voice.stop()
            renderRecording(false)
            if (file == null) {
                snack(getString(R.string.ticket_inbox_voice_failed))
                return@launch
            }
            val picker = TicketAttachmentPickerManager(this@TicketComposerActivity)
            viewModel.addAttachments(listOf(picker.voiceNote(file)))
            viewModel.send(text, projectIndex)
        }
    }

    private fun toggleVoice() {
        if (voiceJob?.isActive == true) return
        if (voice.isRecording) {
            voiceJob = lifecycleScope.launch {
                val file = voice.stop()
                renderRecording(false)
                if (file == null) {
                    snack(getString(R.string.ticket_inbox_voice_failed))
                } else {
                    val picker = TicketAttachmentPickerManager(this@TicketComposerActivity)
                    viewModel.addAttachments(listOf(picker.voiceNote(file)))
                }
            }
        } else {
            askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startVoice() {
        if (voiceJob?.isActive == true) return
        voiceJob = lifecycleScope.launch {
            if (voice.start()) {
                renderRecording(true)
            } else {
                snack(getString(R.string.ticket_inbox_voice_failed))
            }
        }
    }

    private fun renderRecording(recording: Boolean) {
        binding.composer.tvTicketRecording.isVisible = recording
        val label = getString(
            if (recording) R.string.ticket_inbox_stop_voice else R.string.ticket_inbox_record_voice
        )
        binding.composer.btnTicketVoice.apply {
            setIconResource(if (recording) R.drawable.ic_stop else R.drawable.ic_microphone)
            setText(if (recording) R.string.stop else R.string.ticket_inbox_voice_caption)
            contentDescription = label
            TooltipCompat.setTooltipText(this, label)
        }
    }

    private fun snack(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
    }

    companion object {
        private const val HELP_SURFACE_ID = "TicketComposerActivity"

        fun createIntent(context: Context): Intent = Intent(context, TicketComposerActivity::class.java)
    }
}
