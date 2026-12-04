package com.sza.fastmediasorter.ui.diagnostics

import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.logging.LogArchiveEntry
import com.sza.fastmediasorter.core.logging.LogEntryState
import com.sza.fastmediasorter.databinding.ItemLogReviewEntryBinding

/** S5133: the archive inventory; a row is read as name, size and state, and a tap asks for its preview. */
class LogReviewEntryAdapter(
    private val onEntryClick: (LogArchiveEntry) -> Unit,
) : ListAdapter<LogArchiveEntry, LogReviewEntryAdapter.EntryViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EntryViewHolder =
        EntryViewHolder(ItemLogReviewEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: EntryViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class EntryViewHolder(private val binding: ItemLogReviewEntryBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: LogArchiveEntry) {
            val context = binding.root.context
            val size = Formatter.formatShortFileSize(context, entry.sourceBytes)
            val state = when (entry.state) {
                LogEntryState.INCLUDED -> null
                LogEntryState.TRUNCATED -> context.getString(R.string.log_review_entry_shortened)
                LogEntryState.UNREADABLE -> context.getString(R.string.log_review_entry_unreadable)
            }
            binding.tvLogEntryName.text = entry.name
            binding.tvLogEntryDetails.text = listOfNotNull(size, state).joinToString(separator = ", ")
            binding.root.setOnClickListener { onEntryClick(entry) }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<LogArchiveEntry>() {
            override fun areItemsTheSame(oldItem: LogArchiveEntry, newItem: LogArchiveEntry): Boolean =
                oldItem.name == newItem.name

            override fun areContentsTheSame(oldItem: LogArchiveEntry, newItem: LogArchiveEntry): Boolean =
                oldItem == newItem
        }
    }
}
