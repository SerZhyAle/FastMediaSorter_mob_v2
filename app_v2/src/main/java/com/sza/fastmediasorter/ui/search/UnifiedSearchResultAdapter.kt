package com.sza.fastmediasorter.ui.search

import android.content.Context
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemUnifiedSearchResultBinding
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchQueryMatcher
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchResultItem
import com.sza.fastmediasorter.ui.browse.AdapterFileInfoFormatter
import com.sza.fastmediasorter.ui.common.MediaTypeColorCatalog

/** Renders cross-source search results with type badge, metadata, source/subfolder, and actions. */
class UnifiedSearchResultAdapter(
    private val onItemClick: (UnifiedSearchResultItem) -> Unit,
    private val onItemMenuClick: (UnifiedSearchResultItem, View) -> Unit,
) : ListAdapter<UnifiedSearchResultItem, UnifiedSearchResultAdapter.ResultViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ResultViewHolder {
        val binding = ItemUnifiedSearchResultBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ResultViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ResultViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ResultViewHolder(
        private val binding: ItemUnifiedSearchResultBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: UnifiedSearchResultItem) {
            val context = binding.root.context
            binding.tvFileName.text = item.file.name
            binding.tvTypeBadge.text = shortBadgeLabel(item.file.type)
            binding.tvTypeBadge.setTextColor(
                ContextCompat.getColor(context, MediaTypeColorCatalog.colorFor(item.file.type))
            )

            binding.tvSourceLocation.text = if (item.subfolderDisplay.isNotBlank()) {
                "${item.resourceName} / ${item.subfolderDisplay}"
            } else {
                item.resourceName
            }
            binding.tvFileMeta.text = buildMetaLine(context, item)

            binding.cardSearchResult.setOnClickListener { onItemClick(item) }
            binding.cardSearchResult.setOnLongClickListener { view ->
                onItemMenuClick(item, view)
                true
            }
            binding.btnResultMore.setOnClickListener { view ->
                onItemMenuClick(item, view)
            }
        }
    }

    private fun buildMetaLine(context: Context, item: UnifiedSearchResultItem): String {
        val parts = mutableListOf<String>()
        if (item.file.size > 0L) {
            parts.add(Formatter.formatShortFileSize(context, item.file.size))
        }
        val timestamp = UnifiedSearchQueryMatcher.effectiveTimestamp(item.file)
        if (timestamp > 0L) {
            parts.add(AdapterFileInfoFormatter.formatShortDate(context, timestamp))
        }
        if (item.fromCache) {
            parts.add(context.getString(R.string.unified_search_cached_badge))
        }
        return parts.joinToString(META_SEPARATOR)
    }

    private fun shortBadgeLabel(type: MediaType): String = when (type) {
        MediaType.IMAGE -> "IMG"
        MediaType.VIDEO -> "VID"
        MediaType.AUDIO -> "AUD"
        MediaType.GIF -> "GIF"
        MediaType.TEXT -> "TXT"
        MediaType.PDF -> "PDF"
        MediaType.EPUB -> "EPUB"
        MediaType.OFFICE_DOCUMENT -> "DOC"
        MediaType.BINARY_ARCHIVE -> "ZIP"
        MediaType.BINARY_DISK -> "ISO"
        MediaType.BINARY_EXECUTABLE -> "BIN"
        MediaType.BINARY_OTHER -> "FILE"
    }

    private object DiffCallback : DiffUtil.ItemCallback<UnifiedSearchResultItem>() {
        override fun areItemsTheSame(
            oldItem: UnifiedSearchResultItem,
            newItem: UnifiedSearchResultItem,
        ): Boolean = oldItem.resourceId == newItem.resourceId && oldItem.file.path == newItem.file.path

        override fun areContentsTheSame(
            oldItem: UnifiedSearchResultItem,
            newItem: UnifiedSearchResultItem,
        ): Boolean = oldItem == newItem
    }

    private companion object {
        const val META_SEPARATOR = " - "
    }
}
