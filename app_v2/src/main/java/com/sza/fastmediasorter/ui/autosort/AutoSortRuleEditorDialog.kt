package com.sza.fastmediasorter.ui.autosort

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.databinding.DialogAutoSortRuleEditorBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortMediaFlags
import com.sza.fastmediasorter.domain.model.autosort.AutoSortNameMatchMode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortSubfolderMode
import com.sza.fastmediasorter.ui.common.dialog.DialogWindowSizer
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager

/** Dialog for creating or editing a single [AutoSortRule]. */
class AutoSortRuleEditorDialog(
    context: Context,
    private val sources: List<MediaResource>,
    private val writableTargets: List<MediaResource>,
    private val existing: AutoSortRule? = null,
    private val prefilledSourceId: Long? = null,
    private val onSave: (AutoSortRule) -> Unit,
) : Dialog(context) {

    private lateinit var b: DialogAutoSortRuleEditorBinding
    private var selectedSourceId: Long? = null
    private var selectedTargetId: Long? = null
    private var selectedNameMode: AutoSortNameMatchMode = AutoSortNameMatchMode.CONTAINS
    private var selectedSubfolderMode: AutoSortSubfolderMode = AutoSortSubfolderMode.NONE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = DialogAutoSortRuleEditorBinding.inflate(layoutInflater)
        setContentView(b.root)
        val wideLayout = context.isWideLayout()
        val height = if (wideLayout) {
            DialogWindowSizer.resolveBoundedHeightPx(context, WIDE_HEIGHT_FRACTION)
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        DialogWindowSizer.applyTo(this, height, wide = wideLayout)

        setupDropdowns()
        populateForm()

        b.btnCancel.setOnClickListener { dismiss() }
        b.btnSave.setOnClickListener { trySave() }
    }

    override fun onStart() {
        super.onStart()
        DialogHelpEntryManager.attach(this, "dialog_auto_sort_rule_editor")
    }

    private fun setupDropdowns() {
        b.actvEditorSource.setAdapter(
            ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, sources.map { it.name })
        )
        b.actvEditorSource.setOnItemClickListener { _, _, pos, _ ->
            selectedSourceId = sources.getOrNull(pos)?.id
        }

        b.actvEditorTarget.setAdapter(
            ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, writableTargets.map { it.name })
        )
        b.actvEditorTarget.setOnItemClickListener { _, _, pos, _ ->
            selectedTargetId = writableTargets.getOrNull(pos)?.id
        }

        val nameModeLabels = listOf(
            context.getString(R.string.auto_sort_name_mode_contains),
            context.getString(R.string.auto_sort_name_mode_starts_with),
        )
        b.actvNameMatchMode.setAdapter(
            ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, nameModeLabels)
        )
        b.actvNameMatchMode.setOnItemClickListener { _, _, pos, _ ->
            selectedNameMode = if (pos == 1) AutoSortNameMatchMode.STARTS_WITH else AutoSortNameMatchMode.CONTAINS
        }

        val subfolderLabels = listOf(
            context.getString(R.string.auto_sort_subfolder_none),
            context.getString(R.string.auto_sort_subfolder_year),
            context.getString(R.string.auto_sort_subfolder_year_month),
        )
        b.actvSubfolderMode.setAdapter(
            ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, subfolderLabels)
        )
        b.actvSubfolderMode.setOnItemClickListener { _, _, pos, _ ->
            selectedSubfolderMode = when (pos) {
                1 -> AutoSortSubfolderMode.YEAR
                2 -> AutoSortSubfolderMode.YEAR_MONTH
                else -> AutoSortSubfolderMode.NONE
            }
        }
    }

    private fun populateForm() {
        val rule = existing
        b.tvEditorTitle.setText(
            if (rule == null) R.string.auto_sort_editor_title_new else R.string.auto_sort_editor_title_edit
        )
        if (rule != null) {
            b.etRuleName.setText(rule.name)
            selectedSourceId = rule.sourceResourceId
            b.actvEditorSource.setText(sources.firstOrNull { it.id == rule.sourceResourceId }?.name.orEmpty(), false)
            selectedTargetId = rule.targetResourceId
            b.actvEditorTarget.setText(
                writableTargets.firstOrNull { it.id == rule.targetResourceId }?.name.orEmpty(),
                false,
            )
            applyMediaMask(rule.mediaTypesMask)
            selectedNameMode = rule.nameMatchMode
            b.actvNameMatchMode.setText(nameModeLabel(rule.nameMatchMode), false)
            b.etNamePattern.setText(rule.namePattern.orEmpty())
            rule.minSizeBytes?.let { b.etMinSizeMb.setText((it / BYTES_PER_MB).toString()) }
            rule.maxSizeBytes?.let { b.etMaxSizeMb.setText((it / BYTES_PER_MB).toString()) }
            rule.minAgeDays?.let { b.etMinAgeDays.setText(it.toString()) }
            rule.maxAgeDays?.let { b.etMaxAgeDays.setText(it.toString()) }
            b.rbActionMove.isChecked = rule.action == AutoSortAction.MOVE
            b.rbActionCopy.isChecked = rule.action == AutoSortAction.COPY
            b.etTargetSubfolder.setText(rule.targetSubfolder.orEmpty())
            selectedSubfolderMode = rule.subfolderMode
            b.actvSubfolderMode.setText(subfolderModeLabel(rule.subfolderMode), false)
        } else {
            val defaultSource = prefilledSourceId?.let { id -> sources.firstOrNull { it.id == id } }
                ?: sources.firstOrNull()
            selectedSourceId = defaultSource?.id
            b.actvEditorSource.setText(defaultSource?.name.orEmpty(), false)

            val defaultTarget = writableTargets.firstOrNull()
            selectedTargetId = defaultTarget?.id
            b.actvEditorTarget.setText(defaultTarget?.name.orEmpty(), false)

            b.actvNameMatchMode.setText(nameModeLabel(AutoSortNameMatchMode.CONTAINS), false)
            b.actvSubfolderMode.setText(subfolderModeLabel(AutoSortSubfolderMode.NONE), false)
        }
    }

    private fun applyMediaMask(mask: Int) {
        b.cbTypePhotos.isChecked = (mask and AutoSortMediaFlags.PHOTOS) != 0
        b.cbTypeVideos.isChecked = (mask and AutoSortMediaFlags.VIDEOS) != 0
        b.cbTypeAudio.isChecked = (mask and AutoSortMediaFlags.AUDIO) != 0
        b.cbTypeDocuments.isChecked = (mask and AutoSortMediaFlags.DOCUMENTS) != 0
        b.cbTypeArchives.isChecked = (mask and AutoSortMediaFlags.ARCHIVES) != 0
    }

    private fun readMediaMask(): Int {
        var mask = AutoSortMediaFlags.ALL
        if (b.cbTypePhotos.isChecked) mask = mask or AutoSortMediaFlags.PHOTOS
        if (b.cbTypeVideos.isChecked) mask = mask or AutoSortMediaFlags.VIDEOS
        if (b.cbTypeAudio.isChecked) mask = mask or AutoSortMediaFlags.AUDIO
        if (b.cbTypeDocuments.isChecked) mask = mask or AutoSortMediaFlags.DOCUMENTS
        if (b.cbTypeArchives.isChecked) mask = mask or AutoSortMediaFlags.ARCHIVES
        return mask
    }

    private fun trySave() {
        val name = b.etRuleName.text?.toString()?.trim().orEmpty()
        val sourceId = selectedSourceId
        val targetId = selectedTargetId
        val errorRes = when {
            name.isEmpty() -> R.string.auto_sort_error_name_required
            sourceId == null -> R.string.auto_sort_error_source_required
            targetId == null -> R.string.auto_sort_error_target_required
            else -> null
        }
        if (errorRes != null) {
            Toast.makeText(context, errorRes, Toast.LENGTH_SHORT).show()
            return
        }
        val minSizeBytes = b.etMinSizeMb.text?.toString()?.toDoubleOrNull()?.let { (it * BYTES_PER_MB).toLong() }
        val maxSizeBytes = b.etMaxSizeMb.text?.toString()?.toDoubleOrNull()?.let { (it * BYTES_PER_MB).toLong() }
        val rule = AutoSortRule(
            id = existing?.id ?: 0L,
            name = name,
            sourceResourceId = requireNotNull(sourceId),
            priorityOrder = existing?.priorityOrder ?: 0,
            isEnabled = existing?.isEnabled ?: true,
            mediaTypesMask = readMediaMask(),
            namePattern = b.etNamePattern.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
            nameMatchMode = selectedNameMode,
            minSizeBytes = minSizeBytes,
            maxSizeBytes = maxSizeBytes,
            minAgeDays = b.etMinAgeDays.text?.toString()?.toIntOrNull(),
            maxAgeDays = b.etMaxAgeDays.text?.toString()?.toIntOrNull(),
            action = if (b.rbActionCopy.isChecked) AutoSortAction.COPY else AutoSortAction.MOVE,
            targetResourceId = requireNotNull(targetId),
            targetSubfolder = b.etTargetSubfolder.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
            subfolderMode = selectedSubfolderMode,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
        )
        onSave(rule)
        dismiss()
    }

    private fun nameModeLabel(mode: AutoSortNameMatchMode): String = context.getString(
        if (mode == AutoSortNameMatchMode.STARTS_WITH) {
            R.string.auto_sort_name_mode_starts_with
        } else {
            R.string.auto_sort_name_mode_contains
        }
    )

    private fun subfolderModeLabel(mode: AutoSortSubfolderMode): String = context.getString(
        when (mode) {
            AutoSortSubfolderMode.NONE -> R.string.auto_sort_subfolder_none
            AutoSortSubfolderMode.YEAR -> R.string.auto_sort_subfolder_year
            AutoSortSubfolderMode.YEAR_MONTH -> R.string.auto_sort_subfolder_year_month
        }
    )

    private companion object {
        const val WIDE_HEIGHT_FRACTION = 0.90
        const val BYTES_PER_MB = 1024L * 1024L
    }
}
