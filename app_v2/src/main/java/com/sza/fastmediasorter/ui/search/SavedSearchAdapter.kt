package com.sza.fastmediasorter.ui.search

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemSavedSearchBinding
import com.sza.fastmediasorter.domain.model.search.SavedSearchEntry
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchQuickFilter

/** Renders reusable Saved Searches in the Unified Search landing panel. */
class SavedSearchAdapter(
    private val onSelect: (SavedSearchEntry) -> Unit,
    private val onDelete: (SavedSearchEntry) -> Unit,
) : ListAdapter<SavedSearchEntry, SavedSearchAdapter.SavedViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SavedViewHolder {
        val binding = ItemSavedSearchBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return SavedViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SavedViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class SavedViewHolder(
        private val binding: ItemSavedSearchBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: SavedSearchEntry) {
            val context = binding.root.context
            binding.tvSavedSearchName.text = entry.name
            binding.tvSavedSearchSummary.text = summarize(context, entry)
            binding.cardSavedSearch.setOnClickListener { onSelect(entry) }
            binding.btnDeleteSavedSearch.setOnClickListener { onDelete(entry) }
        }
    }

    private fun summarize(context: Context, entry: SavedSearchEntry): String {
        val parts = mutableListOf<String>()
        if (entry.query.isNotBlank()) {
            parts.add("\"${entry.query}\"")
        }
        entry.quickFilters.sortedBy { it.ordinal }.forEach { chip ->
            parts.add(context.getString(chipLabelRes(chip)))
        }
        return parts.joinToString(SUMMARY_SEPARATOR)
    }

    private fun chipLabelRes(chip: UnifiedSearchQuickFilter): Int = when (chip) {
        UnifiedSearchQuickFilter.PHOTOS -> R.string.unified_search_chip_photos
        UnifiedSearchQuickFilter.VIDEOS -> R.string.unified_search_chip_videos
        UnifiedSearchQuickFilter.AUDIO -> R.string.unified_search_chip_audio
        UnifiedSearchQuickFilter.DOCUMENTS -> R.string.unified_search_chip_documents
        UnifiedSearchQuickFilter.FAVORITES -> R.string.unified_search_chip_favorites
        UnifiedSearchQuickFilter.LARGE_FILES -> R.string.unified_search_chip_large
        UnifiedSearchQuickFilter.RECENT -> R.string.unified_search_chip_recent
    }

    private object DiffCallback : DiffUtil.ItemCallback<SavedSearchEntry>() {
        override fun areItemsTheSame(oldItem: SavedSearchEntry, newItem: SavedSearchEntry): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: SavedSearchEntry, newItem: SavedSearchEntry): Boolean =
            oldItem == newItem
    }

    private companion object {
        const val SUMMARY_SEPARATOR = ", "
    }
}
