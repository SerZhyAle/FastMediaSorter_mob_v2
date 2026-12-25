package com.sza.fastmediasorter.ui.duplicates

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.formatFileSize
import com.sza.fastmediasorter.databinding.ItemDuplicateFileBinding
import com.sza.fastmediasorter.databinding.ItemDuplicateGroupBinding
import com.sza.fastmediasorter.domain.compare.ComparePhotoPolicy
import com.sza.fastmediasorter.domain.model.DuplicateGroup
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.ui.common.dragselect.DragSelectTouchListener
import com.sza.fastmediasorter.ui.common.recycler.notifyChangedRuns
import com.sza.fastmediasorter.utils.SafHelper

private const val PAYLOAD_SELECTION = "payload_selection"
private const val PRIMARY_STORAGE_PREFIX = "/storage/emulated/0/"

/** Keeps grouped byte counts and their unit together on one line in wrapped summaries. */
internal fun formatNonBreakingFileSize(context: Context, bytes: Long): String =
    formatFileSize(context, bytes).replace(' ', '\u00A0')

/** Formats a duplicate entry's parent folder path without raw SAF URIs or redundant file name. */
internal fun formatDuplicateParentPath(rawPath: String, fileName: String): String {
    val displayPath = SafHelper.formatDisplayPath(rawPath).trimEnd('/')
    val withoutPrimary = if (displayPath.startsWith(PRIMARY_STORAGE_PREFIX)) {
        displayPath.removePrefix(PRIMARY_STORAGE_PREFIX)
    } else {
        displayPath
    }
    val trimmedName = fileName.trim('/')
    val lastSlash = withoutPrimary.lastIndexOf('/')
    return when {
        trimmedName.isNotEmpty() && withoutPrimary == trimmedName -> "/"
        trimmedName.isNotEmpty() && withoutPrimary.endsWith("/$trimmedName") ->
            withoutPrimary.removeSuffix("/$trimmedName").ifEmpty { "/" }
        lastSlash > 0 -> withoutPrimary.substring(0, lastSlash)
        else -> withoutPrimary
    }
}

class DuplicateGroupAdapter(
    private val onToggleSelection: (file: MediaFile) -> Unit,
    // S0512: within-group drag-select unions a range of file paths into the selection.
    private val onSelectRange: (paths: List<String>) -> Unit = {},
    private val onCompareGroup: (group: DuplicateGroup) -> Unit = {},
) : ListAdapter<DuplicateGroup, DuplicateGroupAdapter.GroupViewHolder>(GroupDiffCallback()) {

    var selectedFilePaths: Set<String> = emptySet()
        set(value) {
            val old = field
            field = value
            if (old == value) return
            // Targeted refresh: only rows whose selection membership flipped are rebound,
            // avoiding a full-list full-refresh flicker on every drag-select tick (S0512).
            boundGroupHolders.forEach { it.refreshSelection(old, value) }
        }

    private val expandedGroups = mutableSetOf<String>()

    // Currently bound group holders, so a selection change can push a targeted refresh
    // into each nested FileAdapter instead of rebinding the whole list.
    private val boundGroupHolders = mutableSetOf<GroupViewHolder>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupViewHolder {
        val binding = ItemDuplicateGroupBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return GroupViewHolder(binding)
    }

    override fun onBindViewHolder(holder: GroupViewHolder, position: Int) {
        boundGroupHolders.add(holder)
        holder.bind(getItem(position))
    }

    override fun onViewRecycled(holder: GroupViewHolder) {
        super.onViewRecycled(holder)
        boundGroupHolders.remove(holder)
        holder.detachDragSelect()
    }

    inner class GroupViewHolder(private val binding: ItemDuplicateGroupBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private val fileAdapter = FileAdapter(
            getSelectedPaths = { selectedFilePaths },
            onToggleClick = onToggleSelection
        )

        // S0512: within-group drag-select. Cross-group is architecturally blocked by the nested RV,
        // so the listener is scoped to this group's inner files RecyclerView.
        private val dragSelectListener = DragSelectTouchListener(object : DragSelectTouchListener.Callback {
            // Duplicates checkboxes are permanently visible - selection is always active.
            override fun isActive(): Boolean = true

            override fun onSelectionStart(position: Int) {
                pathsInRange(position, position)?.let(onSelectRange)
            }

            override fun onSelectionRangeChanged(start: Int, end: Int) {
                pathsInRange(start, end)?.let(onSelectRange)
            }

            override fun onSelectionEnd() = Unit
        })

        init {
            binding.rvFiles.adapter = fileAdapter
            dragSelectListener.attach(binding.rvFiles)
        }

        fun detachDragSelect() {
            dragSelectListener.detach(binding.rvFiles)
        }

        private var boundGroup: DuplicateGroup? = null

        fun refreshSelection(old: Set<String>, new: Set<String>) {
            fileAdapter.refreshSelection(old, new)
            boundGroup?.let(::bindSummary)
        }

        // The selected count keeps a selection visible while its group is collapsed.
        private fun bindSummary(group: DuplicateGroup) {
            val context = itemView.context
            val sizeText = formatNonBreakingFileSize(context, group.fileSize)
            val countText = context.resources.getQuantityString(
                R.plurals.file_count_format_plural,
                group.files.size,
                group.files.size,
            )
            val selected = group.files.count { it.path in selectedFilePaths }
            val selectedText = if (selected > 0) {
                " - " + context.getString(R.string.duplicate_group_selected, selected)
            } else {
                ""
            }
            binding.headerGroup.setSummary("$sizeText - $countText$selectedText")
        }

        private fun pathsInRange(start: Int, end: Int): List<String>? {
            val files = fileAdapter.currentList
            if (files.isEmpty()) return null
            val lo = minOf(start, end).coerceAtLeast(0)
            val hi = maxOf(start, end).coerceAtMost(files.size - 1)
            if (lo > hi) return null
            return files.subList(lo, hi + 1).map { it.path }
        }

        fun bind(group: DuplicateGroup) {
            boundGroup = group
            // S0535: title carries a representative file name; the size/count summary moves to the
            // unified summary slot so it stays informative when the group is collapsed.
            binding.headerGroup.setTitle(group.files.firstOrNull()?.name.orEmpty())
            bindSummary(group)
            binding.headerGroup.setExpandCollapseContentDescriptions(
                R.string.cd_expand_group,
                R.string.cd_collapse_group
            )

            val isExpanded = expandedGroups.contains(group.fullHash)
            binding.headerGroup.setExpanded(isExpanded, notify = false)
            binding.rvFiles.isVisible = isExpanded

            binding.headerGroup.setOnExpandedChangeListener { expanded ->
                if (expanded) {
                    expandedGroups.add(group.fullHash)
                } else {
                    expandedGroups.remove(group.fullHash)
                }
                binding.rvFiles.isVisible = expanded
            }

            val canCompare = ComparePhotoPolicy.selectDuplicatePair(group.files, selectedFilePaths) != null
            binding.btnCompareGroup.isVisible = canCompare
            binding.btnCompareGroup.setOnClickListener { onCompareGroup(group) }

            fileAdapter.submitList(group.files)
        }
    }

    private class GroupDiffCallback : DiffUtil.ItemCallback<DuplicateGroup>() {
        override fun areItemsTheSame(oldItem: DuplicateGroup, newItem: DuplicateGroup): Boolean =
            oldItem.fullHash == newItem.fullHash

        override fun areContentsTheSame(oldItem: DuplicateGroup, newItem: DuplicateGroup): Boolean =
            oldItem == newItem
    }

    private class FileAdapter(
        private val getSelectedPaths: () -> Set<String>,
        private val onToggleClick: (MediaFile) -> Unit
    ) : ListAdapter<MediaFile, FileAdapter.FileViewHolder>(FileDiffCallback()) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
            val binding = ItemDuplicateFileBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return FileViewHolder(binding)
        }

        override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
            holder.bind(getItem(position))
        }

        override fun onBindViewHolder(holder: FileViewHolder, position: Int, payloads: List<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION }) {
                holder.bindSelection(getItem(position))
            } else {
                super.onBindViewHolder(holder, position, payloads)
            }
        }

        // Rebinds only the checkbox of files whose membership flipped between the two selections.
        fun refreshSelection(old: Set<String>, new: Set<String>) {
            notifyChangedRuns(PAYLOAD_SELECTION) { file ->
                (file.path in old) != (file.path in new)
            }
        }

        inner class FileViewHolder(private val binding: ItemDuplicateFileBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(file: MediaFile) {
                binding.tvFileName.text = file.name
                binding.tvFilePath.text = formatDuplicateParentPath(file.path, file.name)
                bindSelection(file)
                binding.root.setOnClickListener {
                    binding.cbSelect.performClick()
                }
            }

            fun bindSelection(file: MediaFile) {
                binding.cbSelect.setOnCheckedChangeListener(null)
                binding.cbSelect.isChecked = getSelectedPaths().contains(file.path)
                binding.cbSelect.setOnClickListener {
                    onToggleClick(file)
                }
            }
        }

        private class FileDiffCallback : DiffUtil.ItemCallback<MediaFile>() {
            override fun areItemsTheSame(oldItem: MediaFile, newItem: MediaFile): Boolean =
                oldItem.path == newItem.path

            override fun areContentsTheSame(oldItem: MediaFile, newItem: MediaFile): Boolean =
                oldItem == newItem
        }
    }
}
