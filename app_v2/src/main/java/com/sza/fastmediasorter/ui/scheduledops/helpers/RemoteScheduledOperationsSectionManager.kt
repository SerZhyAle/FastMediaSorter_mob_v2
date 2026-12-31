package com.sza.fastmediasorter.ui.scheduledops.helpers

import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.RemoteScheduleConsentPrompt
import com.sza.fastmediasorter.databinding.ActivityScheduledOperationsBinding
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleAction
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentPolicy
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleDiagnosisMapper
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleOperation
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleOutcome
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeFailurePanel
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import com.sza.fastmediasorter.ui.scheduledops.RemoteScheduleDirectoryState
import com.sza.fastmediasorter.ui.scheduledops.RemoteScheduleEvent
import com.sza.fastmediasorter.ui.scheduledops.RemoteScheduleTarget
import com.sza.fastmediasorter.ui.scheduledops.RemoteScheduleUiState
import com.sza.fastmediasorter.ui.scheduledops.RemoteScheduledOperationsViewModel
import com.sza.fastmediasorter.ui.scheduledops.ScheduledOperationsActivity
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Manages the target-device selector and remote schedule list inside [ScheduledOperationsActivity].
 * Keeps all remote protocol UI state out of the Activity and switches cleanly between local and remote modes.
 */
class RemoteScheduledOperationsSectionManager(
    private val activity: ScheduledOperationsActivity,
    private val binding: ActivityScheduledOperationsBinding,
    private val viewModel: RemoteScheduledOperationsViewModel,
    private val onModeChanged: (isRemote: Boolean) -> Unit,
) {
    private val failurePanel = ExchangeFailurePanel(binding.remoteScheduleFailurePanel, activity)
    private val historyDialogManager = RemoteScheduledRunHistoryDialogManager(activity)
    private val editorDialogManager = RemoteScheduledOperationDialogManager(
        activity = activity,
        onSubmitCreate = { def, cb -> viewModel.createOperationWithResult(def, cb) },
        onSubmitEdit = { id, orig, edited, cb -> viewModel.updateOperationWithResult(id, orig, edited, cb) },
    )
    private val adapter = RemoteScheduledOperationsAdapter(
        onToggle = viewModel::toggleEnabled,
        onEdit = ::openEditDialog,
        onDelete = ::confirmDelete,
        onRunNow = { op -> viewModel.runNow(op.operationId) },
        onHistory = ::openHistoryDialog,
    )

    private var currentTargets: List<RemoteScheduleTarget> = emptyList()
    private var currentConsentPolicy: RemoteScheduleConsentPolicy = RemoteScheduleConsentPolicy.ASK
    private var hasExchangeAccounts: Boolean = false
    private var isRemoteMode: Boolean = false
    private var consentDialog: AlertDialog? = null
    private var consentCountdownJob: Job? = null

    fun setupViews() {
        binding.rvRemoteScheduledOps.layoutManager = LinearLayoutManager(activity)
        binding.rvRemoteScheduledOps.itemAnimator = null
        binding.rvRemoteScheduledOps.adapter = adapter
        binding.btnRemoteAddScheduledOp.setOnClickListener { openCreateDialog() }
        binding.btnRemoteRefreshScheduled.setOnClickListener { viewModel.refreshList(silent = false) }
        binding.actvScheduleDeviceTarget.setOnItemClickListener { _, _, position, _ ->
            if (position == 0) {
                viewModel.selectLocal()
            } else {
                currentTargets.getOrNull(position - 1)?.let(viewModel::selectTarget)
            }
        }
        setupConsentDropdown()
        applyInitialIntentExtra()
    }

    fun observeData() {
        activity.collectOnLifecycle(viewModel.directoryState) { dir ->
            renderDirectory(dir)
        }
        activity.collectOnLifecycle(viewModel.uiState) { ui ->
            renderUiState(ui)
        }
        activity.collectOnLifecycle(viewModel.consentPolicy) { policy ->
            currentConsentPolicy = policy
            renderConsentDropdown()
        }
        activity.collectOnLifecycle(viewModel.activeConsentPrompt) { prompt ->
            renderConsentPrompt(prompt)
        }
        activity.collectOnLifecycle(viewModel.events) { event ->
            handleEvent(event)
        }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.shouldPollRunning.collectLatest { active ->
                    if (active) {
                        viewModel.runLivePollingLoop()
                    }
                }
            }
        }
    }

    private fun applyInitialIntentExtra() {
        val entryIdentity = activity.intent.getStringExtra(ScheduledOperationsActivity.EXTRA_REMOTE_ENTRY_IDENTITY)
        val deviceId = activity.intent.getStringExtra(ScheduledOperationsActivity.EXTRA_REMOTE_DEVICE_ID)
        if (!entryIdentity.isNullOrBlank() && !deviceId.isNullOrBlank()) {
            activity.intent.removeExtra(ScheduledOperationsActivity.EXTRA_REMOTE_ENTRY_IDENTITY)
            activity.intent.removeExtra(ScheduledOperationsActivity.EXTRA_REMOTE_DEVICE_ID)
            viewModel.requestInitialTarget(entryIdentity, deviceId)
        }
    }

    private fun renderDirectory(dir: RemoteScheduleDirectoryState) {
        currentTargets = dir.targets
        hasExchangeAccounts = dir.hasExchangeAccounts || dir.targets.isNotEmpty()
        renderConsentDropdown()
        if (!hasExchangeAccounts) return

        val labels = buildList {
            add(activity.getString(R.string.remote_schedule_this_device))
            dir.targets.forEach { target -> add(targetLabel(target)) }
        }
        binding.actvScheduleDeviceTarget.setAdapter(
            ArrayAdapter(activity, android.R.layout.simple_list_item_1, labels),
        )
        val selected = viewModel.uiState.value.selectedTarget
        val selectedText = selected?.let(::targetLabel) ?: activity.getString(R.string.remote_schedule_this_device)
        binding.actvScheduleDeviceTarget.setText(selectedText, false)

        val noticeText = when {
            dir.hasExchangeAccounts && !dir.hasScheduleCapableServer ->
                activity.getString(R.string.remote_schedule_server_unsupported)
            dir.hasScheduleCapableServer && !dir.checking && dir.targets.isEmpty() ->
                activity.getString(R.string.remote_schedule_no_other_devices)
            else -> null
        }
        binding.tvScheduleDeviceNotice.isVisible = noticeText != null
        binding.tvScheduleDeviceNotice.text = noticeText
    }

    private fun renderUiState(ui: RemoteScheduleUiState) {
        val target = ui.selectedTarget
        val isRemote = target != null
        isRemoteMode = isRemote
        binding.containerRemoteScheduledOps.isVisible = isRemote
        renderConsentDropdown()
        onModeChanged(isRemote)
        if (target == null) return

        val name = target.device.deviceName
        binding.actvScheduleDeviceTarget.setText(targetLabel(target), false)
        binding.tvRemoteClockNotice.text = activity.getString(R.string.remote_schedule_clock_notice, name)
        binding.progressRemoteScheduledOps.isVisible = ui.loading || ui.busy
        binding.btnRemoteAddScheduledOp.isEnabled = !ui.busy && ui.failure == null
        binding.btnRemoteRefreshScheduled.isEnabled = !ui.loading

        val diagnosis = ui.failure
        if (diagnosis != null) {
            failurePanel.showFailure(diagnosis)
        } else {
            failurePanel.hide()
        }

        binding.tvRemoteTruncatedNotice.isVisible = ui.truncated
        adapter.updatePlaces(ui.places)
        adapter.submitList(ui.operations)
        binding.tvRemoteNoScheduledOps.isVisible = !ui.loading && diagnosis == null && ui.operations.isEmpty()
        binding.tvRemoteNoScheduledOps.text = activity.getString(R.string.remote_schedule_empty, name)

        editorDialogManager.updatePlaces(ui.places, ui.placesLoading, ui.placesFailure)
    }

    private fun handleEvent(event: RemoteScheduleEvent) {
        when (event) {
            is RemoteScheduleEvent.Saved -> toast(
                activity.getString(R.string.remote_schedule_saved, event.deviceName),
            )
            is RemoteScheduleEvent.Deleted -> toast(
                activity.getString(R.string.remote_schedule_deleted, event.deviceName),
            )
            is RemoteScheduleEvent.RunResult -> {
                val res = if (event.started) {
                    R.string.remote_schedule_run_started
                } else {
                    R.string.remote_schedule_run_already_running
                }
                toast(activity.getString(res, event.deviceName))
            }
            is RemoteScheduleEvent.ActionFailed ->
                toast(ExchangeMessageText.twoParts(activity, event.diagnosis.message))
        }
    }

    private fun openCreateDialog() {
        val target = viewModel.uiState.value.selectedTarget ?: return
        viewModel.loadPlaces(force = false)
        val ui = viewModel.uiState.value
        editorDialogManager.show(
            deviceName = target.device.deviceName,
            existing = null,
            initialPlaces = ui.places,
            placesLoading = ui.placesLoading,
            placesFailure = ui.placesFailure,
        )
    }

    private fun openEditDialog(op: RemoteScheduleOperation) {
        val target = viewModel.uiState.value.selectedTarget ?: return
        viewModel.loadPlaces(force = false)
        val ui = viewModel.uiState.value
        editorDialogManager.show(
            deviceName = target.device.deviceName,
            existing = op,
            initialPlaces = ui.places,
            placesLoading = ui.placesLoading,
            placesFailure = ui.placesFailure,
        )
    }

    private fun confirmDelete(op: RemoteScheduleOperation) {
        val deviceName = viewModel.uiState.value.selectedTarget?.device?.deviceName.orEmpty()
        MaterialAlertDialogBuilder(
            activity,
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
        )
            .setTitle(R.string.scheduled_ops_confirm_delete)
            .setMessage(activity.getString(R.string.remote_schedule_delete_confirm_message, deviceName))
            .setPositiveButton(R.string.delete) { _, _ -> viewModel.deleteOperation(op.operationId) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    private fun openHistoryDialog(op: RemoteScheduleOperation) {
        val title = op.definition.name?.takeIf { it.isNotBlank() }
            ?: localizedActionName(op.definition.action)
        activity.lifecycleScope.launch {
            when (val outcome = viewModel.loadHistory(op.operationId)) {
                is RemoteScheduleOutcome.Ok -> historyDialogManager.show(title, outcome.value)
                else -> RemoteScheduleDiagnosisMapper.toDiagnosis(outcome)?.let { diagnosis ->
                    toast(ExchangeMessageText.twoParts(activity, diagnosis.message))
                }
            }
        }
    }

    private fun localizedActionName(action: RemoteScheduleAction): String = when (action) {
        RemoteScheduleAction.COPY -> activity.getString(R.string.scheduled_ops_op_copy)
        RemoteScheduleAction.MOVE -> activity.getString(R.string.scheduled_ops_op_move)
        RemoteScheduleAction.DELETE -> activity.getString(R.string.scheduled_ops_op_delete)
        RemoteScheduleAction.ARCHIVE -> activity.getString(R.string.scheduled_ops_op_archive)
        RemoteScheduleAction.BACKUP -> activity.getString(R.string.remote_schedule_action_backup)
    }

    private fun targetLabel(target: RemoteScheduleTarget): String {
        val program = target.device.product.takeIf(String::isNotBlank)
            ?.let { RemoteDeviceWords.program(activity, it) }
        val base = if (program != null) "${target.device.deviceName} - $program" else target.device.deviceName
        return if (target.device.isOnline) {
            base
        } else {
            val offline = activity.getString(R.string.remote_schedule_device_offline_suffix)
            "$base ($offline)"
        }
    }

    private fun setupConsentDropdown() {
        val options = listOf(
            activity.getString(R.string.remote_schedule_consent_ask),
            activity.getString(R.string.remote_schedule_consent_always),
            activity.getString(R.string.remote_schedule_consent_never),
        )
        binding.actvRemoteScheduleConsent.setAdapter(
            ArrayAdapter(activity, android.R.layout.simple_list_item_1, options),
        )
        binding.actvRemoteScheduleConsent.setOnItemClickListener { _, _, position, _ ->
            val picked = CONSENT_POLICIES.getOrNull(position) ?: return@setOnItemClickListener
            if (picked == RemoteScheduleConsentPolicy.ALWAYS &&
                currentConsentPolicy != RemoteScheduleConsentPolicy.ALWAYS
            ) {
                confirmAllowAlwaysPolicy()
            } else {
                viewModel.setConsentPolicy(picked)
            }
        }
    }

    private fun confirmAllowAlwaysPolicy() {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.remote_schedule_consent_always)
            .setMessage(R.string.remote_schedule_consent_always_warning)
            .setPositiveButton(R.string.remote_schedule_consent_allow) { _, _ ->
                viewModel.setConsentPolicy(RemoteScheduleConsentPolicy.ALWAYS)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> renderConsentDropdown() }
            .setOnCancelListener { renderConsentDropdown() }
            .showBoundTo(activity)
    }

    private fun renderConsentDropdown() {
        val showConsent = !isRemoteMode &&
            (hasExchangeAccounts || currentConsentPolicy != RemoteScheduleConsentPolicy.ASK)
        binding.containerScheduleDeviceTarget.isVisible = hasExchangeAccounts || showConsent
        binding.tilScheduleDeviceTarget.isVisible = hasExchangeAccounts
        binding.tilRemoteScheduleConsent.isVisible = showConsent
        if (!showConsent) return
        val labelRes = when (currentConsentPolicy) {
            RemoteScheduleConsentPolicy.ASK -> R.string.remote_schedule_consent_ask
            RemoteScheduleConsentPolicy.ALWAYS -> R.string.remote_schedule_consent_always
            RemoteScheduleConsentPolicy.NEVER -> R.string.remote_schedule_consent_never
        }
        binding.actvRemoteScheduleConsent.setText(activity.getString(labelRes), false)
    }

    private fun renderConsentPrompt(prompt: RemoteScheduleConsentPrompt?) {
        consentCountdownJob?.cancel()
        consentDialog?.dismiss()
        consentDialog = null
        if (prompt == null) return
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(prompt.title)
            .setMessage(formatPromptMessage(prompt))
            .setPositiveButton(R.string.remote_schedule_consent_allow) { _, _ ->
                viewModel.answerConsentPrompt(prompt.key, accepted = true)
            }
            .setNegativeButton(R.string.remote_schedule_consent_decline) { _, _ ->
                viewModel.answerConsentPrompt(prompt.key, accepted = false)
            }
            .setOnCancelListener {
                viewModel.answerConsentPrompt(prompt.key, accepted = false)
            }
            .showBoundTo(activity)
        consentDialog = dialog
        if (dialog == null) return
        consentCountdownJob = activity.lifecycleScope.launch {
            while (isActive && dialog.isShowing) {
                val remaining = prompt.remainingMillis()
                dialog.setMessage(formatPromptMessage(prompt))
                if (remaining <= 0L) break
                delay(COUNTDOWN_TICK_MS)
            }
        }
    }

    private fun formatPromptMessage(prompt: RemoteScheduleConsentPrompt): String {
        val remainingSeconds = TimeUnit.MILLISECONDS.toSeconds(
            (prompt.remainingMillis() + MILLIS_PER_SECOND - 1L).coerceAtLeast(0L),
        )
        return listOf(
            prompt.summary,
            activity.getString(R.string.remote_schedule_consent_countdown, remainingSeconds),
        ).joinToString("\n\n")
    }

    private fun toast(text: String) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val COUNTDOWN_TICK_MS = 1_000L
        val CONSENT_POLICIES = listOf(
            RemoteScheduleConsentPolicy.ASK,
            RemoteScheduleConsentPolicy.ALWAYS,
            RemoteScheduleConsentPolicy.NEVER,
        )
    }
}
