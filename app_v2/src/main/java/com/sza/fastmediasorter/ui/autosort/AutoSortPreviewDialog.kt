package com.sza.fastmediasorter.ui.autosort

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.databinding.DialogAutoSortPreviewBinding
import com.sza.fastmediasorter.domain.model.autosort.AutoSortPreview
import com.sza.fastmediasorter.domain.model.autosort.AutoSortProgress
import com.sza.fastmediasorter.ui.common.dialog.DialogWindowSizer
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager

/** Dry-run preview and batch progress dialog for [AutoSortRulesActivity]. */
class AutoSortPreviewDialog(
    context: Context,
    private val onToggleItem: (String, Boolean) -> Unit,
    private val onSelectAll: () -> Unit,
    private val onDeselectAll: () -> Unit,
    private val onRun: () -> Unit,
    private val onCancel: () -> Unit,
    private val onDismissed: () -> Unit,
) : Dialog(context) {

    private lateinit var b: DialogAutoSortPreviewBinding
    private lateinit var adapter: AutoSortPreviewAdapter
    private var pendingPreview: AutoSortPreview? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = DialogAutoSortPreviewBinding.inflate(layoutInflater)
        setContentView(b.root)
        val wideLayout = context.isWideLayout()
        val height = if (wideLayout) {
            DialogWindowSizer.resolveBoundedHeightPx(context, WIDE_HEIGHT_FRACTION)
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        DialogWindowSizer.applyTo(this, height, wide = wideLayout)

        adapter = AutoSortPreviewAdapter(onToggleItem)
        b.rvPreviewItems.layoutManager = LinearLayoutManager(context)
        b.rvPreviewItems.itemAnimator = null
        b.rvPreviewItems.adapter = adapter

        b.btnPreviewSelectAll.setOnClickListener { onSelectAll() }
        b.btnPreviewDeselectAll.setOnClickListener { onDeselectAll() }
        b.btnPreviewRun.setOnClickListener { onRun() }
        b.btnPreviewCancel.setOnClickListener { onCancel() }
        setOnDismissListener { onDismissed() }

        pendingPreview?.let(::renderPreview)
    }

    override fun onStart() {
        super.onStart()
        DialogHelpEntryManager.attach(this, "dialog_auto_sort_preview")
    }

    fun renderPreview(preview: AutoSortPreview) {
        pendingPreview = preview
        if (!::b.isInitialized) return

        val selectedItems = preview.items.filter { it.selected }
        if (preview.items.isEmpty()) {
            b.tvPreviewHeadline.text = context.getString(R.string.auto_sort_preview_empty)
            b.layoutPreviewSelectControls.isVisible = false
            b.rvPreviewItems.isVisible = false
            b.btnPreviewRun.isEnabled = false
        } else {
            b.tvPreviewHeadline.text = context.getString(
                R.string.auto_sort_preview_headline,
                selectedItems.size,
                preview.targetFolderCount,
            )
            b.layoutPreviewSelectControls.isVisible = true
            b.rvPreviewItems.isVisible = true
            b.btnPreviewRun.isEnabled = selectedItems.isNotEmpty()
        }
        adapter.submitList(preview.items)
    }

    fun renderProgress(progress: AutoSortProgress?) {
        if (!::b.isInitialized) return
        val running = progress != null
        b.layoutPreviewProgress.isVisible = running
        b.btnPreviewRun.isEnabled = !running && (pendingPreview?.items?.any { it.selected } == true)
        b.layoutPreviewSelectControls.isVisible = !running && (pendingPreview?.items?.isNotEmpty() == true)
        if (progress != null) {
            b.progressAutoSort.max = progress.totalCount.coerceAtLeast(1)
            b.progressAutoSort.progress = progress.currentIndex
            b.tvPreviewProgress.text = context.getString(
                R.string.auto_sort_progress_status,
                progress.currentIndex,
                progress.totalCount,
                progress.currentFileName,
            )
        }
    }

    private companion object {
        const val WIDE_HEIGHT_FRACTION = 0.90
    }
}
