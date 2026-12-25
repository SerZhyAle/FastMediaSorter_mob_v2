package com.sza.fastmediasorter.ui.autosort

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemAutoSortPreviewBinding
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortPreviewItem

class AutoSortPreviewAdapter(
    private val onToggleItem: (String, Boolean) -> Unit,
) : ListAdapter<AutoSortPreviewItem, AutoSortPreviewAdapter.ViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemAutoSortPreviewBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(private val b: ItemAutoSortPreviewBinding) : RecyclerView.ViewHolder(b.root) {

        fun bind(item: AutoSortPreviewItem) {
            val ctx = b.root.context
            b.cbIncludeFile.setOnCheckedChangeListener(null)
            b.cbIncludeFile.isChecked = item.selected
            b.cbIncludeFile.setOnCheckedChangeListener { isChecked ->
                onToggleItem(item.file.path, isChecked)
            }
            val actionTag = ctx.getString(
                if (item.action == AutoSortAction.MOVE) {
                    R.string.auto_sort_action_move
                } else {
                    R.string.auto_sort_action_copy
                }
            )
            val baseLine = "$actionTag -> ${item.displayDestinationFolder}/${item.plannedFileName}"
            val destination = if (item.isRenamedOnConflict) {
                "$baseLine\n${ctx.getString(R.string.auto_sort_conflict_renamed, item.plannedFileName)}"
            } else {
                baseLine
            }
            b.cbIncludeFile.setTitle(item.file.name)
            b.cbIncludeFile.setSubtitle(destination)
            // setTitle names the focus stop after the file only; the destination must be spoken too.
            b.cbIncludeFile.contentDescription = "${item.file.name}, $destination"
        }
    }

    private companion object DiffCallback : DiffUtil.ItemCallback<AutoSortPreviewItem>() {
        override fun areItemsTheSame(oldItem: AutoSortPreviewItem, newItem: AutoSortPreviewItem): Boolean =
            oldItem.file.path == newItem.file.path

        override fun areContentsTheSame(oldItem: AutoSortPreviewItem, newItem: AutoSortPreviewItem): Boolean =
            oldItem == newItem
    }
}
