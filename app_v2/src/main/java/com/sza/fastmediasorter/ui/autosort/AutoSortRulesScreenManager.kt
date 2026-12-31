package com.sza.fastmediasorter.ui.autosort

import android.content.Intent
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityAutoSortRulesBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.autosort.AutoSortIssueCode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortStarterTemplate
import com.sza.fastmediasorter.domain.model.autosort.AutoSortValidationIssue
import com.sza.fastmediasorter.domain.usecase.autosort.ApplyAutoSortStarterTemplateUseCase
import com.sza.fastmediasorter.ui.scheduledops.ScheduledOperationsActivity
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.collectOnLifecycle

private const val TOOLBAR_TITLE_MAX_LINES = 2

/** Owns view binding, adapter wiring, dialogs, and user feedback for [AutoSortRulesActivity]. */
class AutoSortRulesScreenManager(
    private val activity: AutoSortRulesActivity,
    private val binding: ActivityAutoSortRulesBinding,
    private val viewModel: AutoSortRulesViewModel,
) {
    private lateinit var rulesAdapter: AutoSortRulesAdapter
    private var previewDialog: AutoSortPreviewDialog? = null

    fun setupViews() {
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setUpNavigation(activity)
        binding.toolbar.wrapTitle(TOOLBAR_TITLE_MAX_LINES)

        rulesAdapter = AutoSortRulesAdapter(
            onToggle = viewModel::toggleRule,
            onMoveUp = { rule -> viewModel.moveRule(rule, moveUp = true) },
            onMoveDown = { rule -> viewModel.moveRule(rule, moveUp = false) },
            onPreview = { rule ->
                viewModel.setSourceFilter(rule.sourceResourceId)
                viewModel.buildPreview(singleRuleId = rule.id)
            },
            onEdit = ::openRuleEditor,
            onDelete = ::confirmDeleteRule,
            resourceNameProvider = viewModel::resourceNameOf,
        )

        binding.rvAutoSortRules.layoutManager = LinearLayoutManager(activity)
        binding.rvAutoSortRules.itemAnimator = null
        binding.rvAutoSortRules.adapter = rulesAdapter

        binding.btnAddRule.setOnClickListener { openRuleEditor(null) }
        binding.btnPreviewAndRun.setOnClickListener { viewModel.buildPreview() }
        binding.btnScheduleAutoSort.setOnClickListener { openScheduleScreen() }
        binding.btnUndoLastBatch.setOnClickListener { viewModel.undoLastBatch() }

        binding.btnTemplateByMedia.setOnClickListener {
            applyTemplate(AutoSortStarterTemplate.SORT_BY_MEDIA_TYPE)
        }
        binding.btnTemplatePhotosDate.setOnClickListener {
            applyTemplate(AutoSortStarterTemplate.SORT_PHOTOS_BY_YEAR_MONTH)
        }
        binding.btnTemplateScreenshots.setOnClickListener {
            applyTemplate(AutoSortStarterTemplate.SEPARATE_SCREENSHOTS)
        }
    }

    fun observeData() {
        activity.collectOnLifecycle(viewModel.resources) { resources ->
            bindSourceDropdown(resources)
            // Rule cards resolve resource names at bind time and the rules may have arrived first.
            rulesAdapter.notifyItemRangeChanged(0, rulesAdapter.itemCount)
        }
        // A template or a rule's Preview picks a folder on its own, and the field has to name it.
        activity.collectOnLifecycle(viewModel.selectedSourceId) { showSourceLabel(viewModel.resources.value) }
        activity.collectOnLifecycle(viewModel.rules) { rules ->
            rulesAdapter.submitList(rules)
            binding.containerEmptyState.isVisible = rules.isEmpty()
            // Both take the leftover height, so only one of them may be in the layout at a time.
            binding.rvAutoSortRules.isVisible = rules.isNotEmpty()
            binding.btnPreviewAndRun.isEnabled = rules.isNotEmpty()
        }
        activity.collectOnLifecycle(viewModel.previewState) { preview ->
            if (preview != null) {
                val dlg = previewDialog ?: AutoSortPreviewDialog(
                    context = activity,
                    onToggleItem = viewModel::togglePreviewItem,
                    onSelectAll = { viewModel.setAllPreviewSelected(true) },
                    onDeselectAll = { viewModel.setAllPreviewSelected(false) },
                    onRun = viewModel::executeSelectedPreview,
                    onCancel = {
                        viewModel.cancelExecution()
                        viewModel.dismissPreview()
                    },
                    onDismissed = { previewDialog = null },
                ).also {
                    previewDialog = it
                    it.showBoundToHost(activity)
                }
                dlg.renderPreview(preview)
            } else {
                previewDialog?.dismiss()
                previewDialog = null
            }
        }
        activity.collectOnLifecycle(viewModel.executionProgress) { progress ->
            previewDialog?.renderProgress(progress)
        }
        activity.collectOnLifecycle(viewModel.lastResult) { result ->
            if (result == null) {
                binding.cardLastResult.isVisible = false
            } else {
                binding.cardLastResult.isVisible = true
                val base = activity.getString(
                    R.string.auto_sort_result_summary,
                    result.movedCount,
                    result.copiedCount,
                    result.targetFolderCount,
                )
                val renamedText = if (result.renamedItems.isNotEmpty()) {
                    val names = result.renamedItems.take(MAX_RENAMED_NAMES).joinToString(", ") { it.finalName }
                    "\n" + activity.getString(R.string.auto_sort_result_renamed_note, names)
                } else {
                    ""
                }
                binding.tvLastResultSummary.text = base + renamedText
                binding.btnUndoLastBatch.isVisible = result.undoRecords.isNotEmpty()
            }
        }
        activity.collectOnLifecycle(viewModel.blockingIssue) { issue ->
            if (issue != null) {
                showIssueDialog(issue)
                viewModel.clearBlockingIssue()
            }
        }
        activity.collectOnLifecycle(viewModel.undoMessage) { restored ->
            if (restored != null) {
                Toast.makeText(
                    activity,
                    activity.getString(R.string.auto_sort_undo_done, restored),
                    Toast.LENGTH_SHORT,
                ).show()
                viewModel.clearUndoMessage()
            }
        }
    }

    private fun bindSourceDropdown(resources: List<MediaResource>) {
        val allLabel = activity.getString(R.string.auto_sort_all_folders)
        val labels = listOf(allLabel) + resources.map { it.name }
        binding.actvSourceFolder.setAdapter(
            ArrayAdapter(activity, android.R.layout.simple_dropdown_item_1line, labels)
        )
        showSourceLabel(resources)
        binding.actvSourceFolder.setOnItemClickListener { _, _, pos, _ ->
            val pickedId = if (pos == 0) null else resources.getOrNull(pos - 1)?.id
            viewModel.setSourceFilter(pickedId)
        }
    }

    private fun showSourceLabel(resources: List<MediaResource>) {
        val currentId = viewModel.selectedSourceId.value
        val label = resources.firstOrNull { it.id == currentId }?.name
            ?: activity.getString(R.string.auto_sort_all_folders)
        binding.actvSourceFolder.setText(label, false)
    }

    private fun applyTemplate(template: AutoSortStarterTemplate) {
        val outcome = viewModel.applyStarterTemplate(
            template,
            ApplyAutoSortStarterTemplateUseCase.TemplateRuleLabels(
                photosRuleName = activity.getString(R.string.auto_sort_rule_photos),
                videosRuleName = activity.getString(R.string.auto_sort_rule_videos),
                audioRuleName = activity.getString(R.string.auto_sort_rule_audio),
                documentsRuleName = activity.getString(R.string.auto_sort_rule_documents),
                photosByDateRuleName = activity.getString(R.string.auto_sort_rule_photos_by_date),
                screenshotsRuleName = activity.getString(R.string.auto_sort_rule_screenshots),
            ),
        )
        when (outcome) {
            is TemplateSource.Folder -> Unit
            TemplateSource.NotAFolder -> showNotice(R.string.auto_sort_error_source_required)
            TemplateSource.NoWritableFolder -> showNoWritableFolder()
        }
    }

    private fun openRuleEditor(existing: AutoSortRule?) {
        val allResources = viewModel.resources.value
        val writable = viewModel.writableResources
        if (writable.isEmpty()) {
            showNoWritableFolder()
            return
        }
        AutoSortRuleEditorDialog(
            context = activity,
            sources = allResources,
            writableTargets = writable,
            existing = existing,
            prefilledSourceId = viewModel.selectedSourceId.value,
            onSave = viewModel::saveRule,
        ).showBoundToHost(activity)
    }

    private fun showNoWritableFolder() = showNotice(R.string.auto_sort_no_writable_folder)

    private fun showNotice(@StringRes message: Int) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.auto_sort_rules_title)
            .setMessage(message)
            .setPositiveButton(R.string.ok, null)
            .showBoundToHost(activity)
    }

    private fun confirmDeleteRule(rule: AutoSortRule) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.auto_sort_delete_confirm_title)
            .setMessage(activity.getString(R.string.auto_sort_delete_confirm_msg, rule.name))
            .setPositiveButton(R.string.cleanup_delete) { _, _ -> viewModel.deleteRule(rule.id) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
    }

    private fun openScheduleScreen() {
        val sourceId = viewModel.selectedSourceId.value ?: viewModel.rules.value.firstOrNull()?.sourceResourceId
        val intent = Intent(activity, ScheduledOperationsActivity::class.java).apply {
            sourceId?.let { putExtra(ScheduledOperationsActivity.EXTRA_SOURCE_RESOURCE_ID, it) }
            putExtra(ScheduledOperationsActivity.EXTRA_PRESELECT_AUTO_SORT, true)
        }
        activity.startActivity(intent)
    }

    private fun showIssueDialog(issue: AutoSortValidationIssue) {
        val msg = when (issue.code) {
            AutoSortIssueCode.SOURCE_OFFLINE,
            AutoSortIssueCode.TARGET_OFFLINE ->
                activity.getString(R.string.auto_sort_issue_offline, issue.resourceName)
            AutoSortIssueCode.SOURCE_PIN_LOCKED,
            AutoSortIssueCode.TARGET_PIN_LOCKED ->
                activity.getString(R.string.auto_sort_issue_pin, issue.resourceName)
            AutoSortIssueCode.SOURCE_READ_ONLY,
            AutoSortIssueCode.TARGET_READ_ONLY ->
                activity.getString(R.string.auto_sort_issue_read_only, issue.resourceName)
            AutoSortIssueCode.SOURCE_MISSING,
            AutoSortIssueCode.TARGET_MISSING ->
                activity.getString(R.string.auto_sort_issue_missing, issue.resourceName)
            AutoSortIssueCode.NO_ENABLED_RULES ->
                activity.getString(R.string.auto_sort_issue_no_rules)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.auto_sort_rules_title)
            .setMessage(msg)
            .setPositiveButton(R.string.ok, null)
            .showBoundToHost(activity)
    }

    private companion object {
        const val MAX_RENAMED_NAMES = 4
    }
}
