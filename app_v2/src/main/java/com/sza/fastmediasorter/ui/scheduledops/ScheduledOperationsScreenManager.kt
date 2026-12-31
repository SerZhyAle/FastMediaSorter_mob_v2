package com.sza.fastmediasorter.ui.scheduledops

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import androidx.activity.result.ActivityResultLauncher
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.databinding.ActivityScheduledOperationsBinding
import com.sza.fastmediasorter.databinding.ItemScheduledLogRowBinding
import com.sza.fastmediasorter.domain.model.PermissionTask
import com.sza.fastmediasorter.domain.model.ScheduledLogEntry
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.ScheduledRunStatus
import com.sza.fastmediasorter.ui.autosort.AutoSortRulesActivity
import com.sza.fastmediasorter.ui.common.permissions.permissionRationale
import com.sza.fastmediasorter.ui.common.permissions.permissionRationaleShort
import com.sza.fastmediasorter.ui.main.helpers.ResourcePasswordManager
import com.sza.fastmediasorter.ui.scheduledops.helpers.RemoteScheduledOperationsSectionManager
import com.sza.fastmediasorter.ui.scheduledops.helpers.ScheduledRunHistoryDialogManager
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/** Keeps scheduled-operations UI behavior out of the Activity lifecycle host. */
class ScheduledOperationsScreenManager(
    private val activity: ScheduledOperationsActivity,
    private val binding: ActivityScheduledOperationsBinding,
    mediaCapabilities: MediaCapabilities,
    private val scheduledViewModel: ScheduledOperationsViewModel,
    remoteScheduledViewModel: RemoteScheduledOperationsViewModel,
    private val notificationsPermissionLauncher: ActivityResultLauncher<String>,
    folderPickerLauncher: ActivityResultLauncher<Uri?>,
    imagePickerLauncher: ActivityResultLauncher<Array<String>>,
) {
    private val dialogManager = ScheduledOperationsDialogManager(
        host = activity,
        mediaCapabilities = mediaCapabilities,
        scheduledViewModel = scheduledViewModel,
        folderPickerLauncher = folderPickerLauncher,
        imagePickerLauncher = imagePickerLauncher,
    )
    private val remoteSectionManager = RemoteScheduledOperationsSectionManager(
        activity = activity,
        binding = binding,
        viewModel = remoteScheduledViewModel,
        onModeChanged = ::onScheduleModeChanged,
    )
    private val runHistoryDialogManager = ScheduledRunHistoryDialogManager(activity)
    private val pinPrompt by lazy { ResourcePasswordManager(activity, activity.layoutInflater) }
    private lateinit var scheduledAdapter: ScheduledOperationsAdapter
    private var reconcileJob: Job? = null
    private var historyJob: Job? = null
    private var historyVisible = false
    private var isRemoteMode = false

    fun setupViews() {
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setUpNavigation(activity)
        binding.toolbar.wrapTitle(TOOLBAR_TITLE_MAX_LINES)
        scheduledAdapter = ScheduledOperationsAdapter(
            onToggle = ::onToggleOperation,
            onEdit = ::showScheduledOperationDialog,
            onDelete = ::confirmDeleteScheduledOp,
            onRunNow = ::onRunOperationNow,
            onHistory = ::showRunHistory,
            onRunStatus = ::showLastRun,
            resourceNameProvider = scheduledViewModel::resourceNameOf,
        )
        binding.rvScheduledOps.layoutManager = LinearLayoutManager(activity)
        binding.rvScheduledOps.itemAnimator = null
        binding.rvScheduledOps.adapter = scheduledAdapter
        binding.rowScheduledOpsEnabled.setOnCheckedChangeListener { isChecked ->
            scheduledViewModel.setEnabled(isChecked)
            renderContentVisibility(isChecked)
            if (isChecked) checkAndRequestScheduledPermissions()
        }
        binding.btnAddScheduledOp.setOnClickListener { showScheduledOperationDialog(null) }
        binding.btnRunAllScheduled.setOnClickListener { scheduledViewModel.runAllNow() }
        binding.btnTogglePauseScheduled.setOnClickListener {
            scheduledViewModel.setPaused(!scheduledViewModel.isPaused.value)
        }
        binding.btnScheduledLog.setOnClickListener { toggleHistory() }
        binding.btnScheduledHistoryClear.setOnClickListener { confirmClearHistory() }
        binding.btnClearAllScheduled.setOnClickListener { confirmClearAll() }
        binding.btnOpenAutoSortRules.setOnClickListener {
            activity.startActivity(AutoSortRulesActivity.createIntent(activity))
        }
        dialogManager.restoreDialog(scheduledViewModel.resources.value)
        remoteSectionManager.setupViews()
    }

    fun observeData() {
        activity.collectOnLifecycle(scheduledViewModel.operations) { ops ->
            scheduledAdapter.submitList(ops)
            binding.tvNoScheduledOps.isVisible = !isRemoteMode && ops.isEmpty() && scheduledViewModel.isEnabled.value
        }
        activity.collectOnLifecycle(scheduledViewModel.loadedOperations) { scheduleToggleReconcile() }
        activity.collectOnLifecycle(scheduledViewModel.resourceNames) {
            scheduledAdapter.notifyItemRangeChanged(0, scheduledAdapter.itemCount)
        }
        activity.collectOnLifecycle(scheduledViewModel.resources) {
            autoOpenFromBrowse()
        }
        activity.collectOnLifecycle(scheduledViewModel.isEnabled) { enabled ->
            binding.rowScheduledOpsEnabled.setCheckedSilently(enabled)
            renderContentVisibility(enabled)
            if (enabled) autoOpenFromBrowse()
        }
        activity.collectOnLifecycle(scheduledViewModel.isPaused) { paused ->
            binding.btnTogglePauseScheduled.setIconResource(
                if (paused) R.drawable.ic_play else R.drawable.ic_pause,
            )
            val label = activity.getString(
                if (paused) {
                    R.string.scheduled_ops_action_resume_all
                } else {
                    R.string.scheduled_ops_action_pause_all
                },
            )
            binding.btnTogglePauseScheduled.contentDescription = label
            // Only the landscape layout labels this button; the portrait one is icon-only and must stay so.
            if (binding.btnTogglePauseScheduled.text.isNotEmpty()) binding.btnTogglePauseScheduled.text = label
        }
        activity.collectOnLifecycle(scheduledViewModel.autoSortRuleCount) { count ->
            binding.tvAutoSortRulesSummary.text = if (count == 0) {
                activity.getString(R.string.auto_sort_scheduled_summary_empty)
            } else {
                activity.getString(R.string.auto_sort_scheduled_summary_count, count)
            }
        }
        remoteSectionManager.observeData()
    }

    fun onFolderPicked(uri: Uri?) {
        dialogManager.onFolderPicked(uri)
    }

    fun onWatchImagePicked(uri: Uri?) {
        dialogManager.onWatchImagePicked(uri)
    }

    fun updateNotificationPermissionButton() {
        val button = binding.btnScheduledNotificationPermission
        if (isRemoteMode || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            button.isVisible = false
            return
        }
        button.isVisible = !hasNotificationPermission()
        button.text = activity.permissionRationaleShort(
            Manifest.permission.POST_NOTIFICATIONS,
            PermissionTask.SCHEDULED_OPERATIONS,
        )
        button.setOnClickListener {
            notificationsPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun onScheduleModeChanged(remote: Boolean) {
        if (isRemoteMode == remote) return
        isRemoteMode = remote
        binding.rowScheduledOpsEnabled.isVisible = !remote
        binding.cardAutoSortRules.isVisible = !remote
        if (remote) {
            binding.btnScheduledNotificationPermission.isVisible = false
            binding.layoutScheduledOpsActions.isVisible = false
            binding.containerScheduledHistory.isVisible = false
            binding.tvNoScheduledOps.isVisible = false
            binding.rvScheduledOps.isVisible = false
        } else {
            binding.containerScheduledHistory.isVisible = historyVisible
            renderContentVisibility(scheduledViewModel.isEnabled.value)
            updateNotificationPermissionButton()
        }
    }

    private fun renderContentVisibility(enabled: Boolean) {
        if (isRemoteMode) return
        binding.layoutScheduledOpsActions.isVisible = enabled
        binding.tvNoScheduledOps.isVisible = enabled && scheduledViewModel.operations.value.isEmpty()
        binding.rvScheduledOps.isVisible = enabled
    }

    private fun scheduleToggleReconcile() {
        reconcileJob?.cancel()
        reconcileJob = activity.lifecycleScope.launch {
            delay(RECONCILE_DEBOUNCE_MS)
            val desired = scheduledViewModel.reconcileTarget() ?: return@launch
            Timber.d("ScheduledOperationsScreenManager: reconciled toggle -> %b", desired)
            scheduledViewModel.setEnabled(desired)
        }
    }

    private fun toggleHistory() {
        historyVisible = !historyVisible
        binding.containerScheduledHistory.isVisible = historyVisible
        if (historyVisible) renderHistory()
    }

    private fun renderHistory() {
        historyJob?.cancel()
        historyJob = activity.lifecycleScope.launch {
            val entries = scheduledViewModel.loadHistory()
            val rows = binding.containerScheduledHistoryRows
            rows.removeAllViews()
            binding.tvScheduledHistoryEmpty.isVisible = entries.isEmpty()
            entries.forEach { entry -> rows.addView(buildHistoryRow(entry)) }
        }
    }

    /**
     * S4493: a failed or skipped line is worded in the interface language and its English log text sits
     * behind "Details" - the persisted line carries no reason code, so the sentence stays generic.
     */
    private fun buildHistoryRow(entry: ScheduledLogEntry): View {
        val row = ItemScheduledLogRowBinding.inflate(
            LayoutInflater.from(activity),
            binding.containerScheduledHistoryRows,
            false,
        )
        row.tvLogHeadline.text = buildString {
            entry.timestamp?.let { timestamp -> append(timestamp) }
            entry.operation?.let { append("  ·  ").append(it) }
            if (entry.source != null && entry.target != null) {
                append("\n").append(entry.source).append(" → ").append(entry.target)
            }
        }
        val sentence = when {
            entry.isError -> activity.getString(R.string.scheduled_ops_log_failed)
            entry.isSkipped -> activity.getString(R.string.scheduled_op_reason_skipped_other)
            else -> null
        }
        row.tvLogMessage.text = sentence ?: entry.message
        row.tvLogMessage.setTextColor(
            MaterialColors.getColor(
                row.tvLogMessage,
                if (entry.isError) {
                    androidx.appcompat.R.attr.colorError
                } else {
                    com.google.android.material.R.attr.colorOnSurfaceVariant
                },
            ),
        )
        if (sentence != null) {
            row.btnLogDetails.isVisible = true
            row.btnLogDetails.setOnClickListener { runHistoryDialogManager.showDetails(entry.message) }
        }
        row.root.contentDescription = if (sentence != null) "${row.tvLogHeadline.text}. $sentence" else entry.raw
        return row.root
    }

    /** The card's own journal, headed by the same "source -> target" names the card shows. */
    private fun showRunHistory(op: ScheduledOperation) {
        runHistoryDialogManager.show(op.id, scheduleLabelOf(op))
    }

    private fun showLastRun(op: ScheduledOperation) {
        runHistoryDialogManager.showLastRun(
            op.id,
            scheduleLabelOf(op),
            ScheduledRunStatus.isSkipped(op.lastRunStatus),
        )
    }

    private fun scheduleLabelOf(op: ScheduledOperation): String {
        val unknown = activity.getString(R.string.scheduled_op_unknown_resource)
        val source = scheduledViewModel.resourceNameOf(op.sourceResourceId) ?: unknown
        return if (op.targetResourceId == null) {
            source
        } else {
            "$source → ${scheduledViewModel.resourceNameOf(op.targetResourceId) ?: unknown}"
        }
    }

    private fun confirmClearHistory() {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.scheduled_ops_history_clear_confirm)
            .setPositiveButton(R.string.delete) { _, _ ->
                activity.lifecycleScope.launch {
                    scheduledViewModel.clearLog().join()
                    renderHistory()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    private fun confirmClearAll() {
        MaterialAlertDialogBuilder(
            activity,
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
        )
            .setTitle(R.string.scheduled_ops_confirm_clear)
            .setPositiveButton(R.string.delete) { _, _ ->
                activity.lifecycleScope.launch {
                    scheduledViewModel.operations.value.forEach { op -> scheduledViewModel.delete(op.id) }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    private fun confirmDeleteScheduledOp(op: ScheduledOperation) {
        MaterialAlertDialogBuilder(
            activity,
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
        )
            .setTitle(R.string.scheduled_ops_confirm_delete)
            .setPositiveButton(R.string.delete) { _, _ -> scheduledViewModel.delete(op.id) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    private fun onToggleOperation(op: ScheduledOperation) {
        if (op.isEnabled) {
            scheduledViewModel.toggleEnabled(op)
            return
        }
        // SOURCE-PIN 0.1 rule 2: re-enabling a schedule on a protected source requires its PIN.
        activity.lifecycleScope.launch {
            val source = op.sourceResourceId?.let { scheduledViewModel.resolveResourceById(it) }
            if (source?.isPinProtected == true) {
                pinPrompt.checkResourcePin(
                    resource = source,
                    onDismissedWithoutPin = {
                        val index = scheduledAdapter.currentList.indexOfFirst { it.id == op.id }
                        if (index >= 0) scheduledAdapter.notifyItemChanged(index)
                    },
                    onPasswordValidated = { scheduledViewModel.toggleEnabled(op) },
                )
            } else {
                scheduledViewModel.toggleEnabled(op)
            }
        }
    }

    private fun onRunOperationNow(op: ScheduledOperation) {
        // SOURCE-PIN 0.1 rule 2: manual execution on a protected source asks for its PIN first.
        activity.lifecycleScope.launch {
            val source = op.sourceResourceId?.let { scheduledViewModel.resolveResourceById(it) }
            if (source?.isPinProtected == true) {
                pinPrompt.runBehindPin(source) { scheduledViewModel.runNow(op.id) }
            } else {
                scheduledViewModel.runNow(op.id)
            }
        }
    }

    private fun showScheduledOperationDialog(existing: ScheduledOperation?) {
        openScheduledOperationDialog(existing, prefilledSourceId = null, preselectAutoSort = false)
    }

    private fun openScheduledOperationDialog(
        existing: ScheduledOperation?,
        prefilledSourceId: Long?,
        preselectAutoSort: Boolean = false,
    ) {
        dialogManager.openScheduledOperationDialog(
            resources = scheduledViewModel.resources.value,
            existing = existing,
            prefilledSourceId = prefilledSourceId,
            preselectAutoSort = preselectAutoSort,
        )
    }

    private fun autoOpenFromBrowse() {
        val sourceId = activity.intent.getLongExtra(
            ScheduledOperationsActivity.EXTRA_SOURCE_RESOURCE_ID,
            NO_RESOURCE_ID,
        )
        val preselectAutoSort = activity.intent.getBooleanExtra(
            ScheduledOperationsActivity.EXTRA_PRESELECT_AUTO_SORT,
            false,
        )
        val ready = scheduledViewModel.isEnabled.value && scheduledViewModel.dialogSession == null &&
            scheduledViewModel.resources.value.isNotEmpty() &&
            (sourceId != NO_RESOURCE_ID || preselectAutoSort)
        if (!ready) return
        activity.intent.removeExtra(ScheduledOperationsActivity.EXTRA_SOURCE_RESOURCE_ID)
        activity.intent.removeExtra(ScheduledOperationsActivity.EXTRA_PRESELECT_AUTO_SORT)
        openScheduledOperationDialog(
            existing = null,
            prefilledSourceId = sourceId.takeIf { it != NO_RESOURCE_ID },
            preselectAutoSort = preselectAutoSort,
        )
    }

    private fun checkAndRequestScheduledPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission()) {
            notificationsPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        if (!BuildConfig.DECLARES_BATTERY_OPTIMIZATION) return
        val powerManager = activity.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (!powerManager.isIgnoringBatteryOptimizations(activity.packageName)) {
            explainThenOpenBatteryOptimizationScreen()
        }
    }

    private fun hasNotificationPermission(): Boolean = ContextCompat.checkSelfPermission(
        activity,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun explainThenOpenBatteryOptimizationScreen() {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.perm_title_battery_optimization)
            .setMessage(activity.permissionRationale(Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS))
            .setPositiveButton(R.string.grant_permission) { _, _ -> openBatteryOptimizationScreen() }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    private fun openBatteryOptimizationScreen() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${activity.packageName}")
            }
            activity.startActivity(intent)
        } catch (error: ActivityNotFoundException) {
            Timber.w(error, "battery optimization screen unavailable")
        }
    }

    private companion object {
        const val RECONCILE_DEBOUNCE_MS = 250L
        const val NO_RESOURCE_ID = -1L
        const val TOOLBAR_TITLE_MAX_LINES = 2
    }
}
