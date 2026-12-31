package com.sza.fastmediasorter.ui.diagnostics

import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.logging.DiagnosticArchive
import com.sza.fastmediasorter.core.logging.LogArchiveEntry
import com.sza.fastmediasorter.core.logging.LogEntryState
import com.sza.fastmediasorter.databinding.ItemLogReviewEntryBinding

/** One inventory row: the entry and whether the user keeps it in what is sent. */
data class LogReviewRow(val entry: LogArchiveEntry, val included: Boolean) {
    /** The environment summary is part of every archive (DIAGNOSTIC-REPORT rule 1). */
    val removable: Boolean get() = entry.name != DiagnosticArchive.ENVIRONMENT_ENTRY
}

/**
 * S5133: the archive inventory; a row is read as name, size and state. A tap on the text asks for its
 * preview, the checkbox keeps the entry in the archive or leaves it out.
 */
class LogReviewEntryAdapter(
    private val onEntryClick: (LogArchiveEntry) -> Unit,
    private val onIncludedChange: (LogArchiveEntry, Boolean) -> Unit,
) : ListAdapter<LogReviewRow, LogReviewEntryAdapter.EntryViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EntryViewHolder =
        EntryViewHolder(ItemLogReviewEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: EntryViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class EntryViewHolder(private val binding: ItemLogReviewEntryBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: LogReviewRow) {
            val context = binding.root.context
            val entry = row.entry
            val size = Formatter.formatShortFileSize(context, entry.sourceBytes)
            val state = when (entry.state) {
                LogEntryState.INCLUDED -> null
                LogEntryState.TRUNCATED -> context.getString(R.string.log_review_entry_shortened)
                LogEntryState.OMITTED -> context.getString(R.string.log_review_entry_omitted)
                LogEntryState.UNREADABLE -> context.getString(R.string.log_review_entry_unreadable)
            }
            val choice = when {
                !row.removable -> context.getString(R.string.log_review_entry_always_included)
                !row.included -> context.getString(R.string.log_review_entry_left_out)
                else -> null
            }
            binding.tvLogEntryName.text = entry.name
            binding.tvLogEntryDetails.text = listOfNotNull(size, state, choice).joinToString(separator = ", ")
            binding.layoutLogEntryOpen.setOnClickListener { onEntryClick(entry) }
            bindCheckBox(row)
        }

        private fun bindCheckBox(row: LogReviewRow) {
            val box = binding.cbLogEntryInclude
            // Detached first: a recycled row would report its new state as the user's choice.
            box.setOnCheckedChangeListener(null)
            box.isChecked = row.included
            box.isEnabled = row.removable
            box.contentDescription = box.context.getString(R.string.log_review_entry_include, row.entry.name)
            box.setOnCheckedChangeListener { checked -> onIncludedChange(row.entry, checked) }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<LogReviewRow>() {
            override fun areItemsTheSame(oldItem: LogReviewRow, newItem: LogReviewRow): Boolean =
                oldItem.entry.name == newItem.entry.name

            override fun areContentsTheSame(oldItem: LogReviewRow, newItem: LogReviewRow): Boolean =
                oldItem == newItem

            // A payload keeps the same view holder, so the ticked checkbox keeps D-pad and keyboard focus.
            override fun getChangePayload(oldItem: LogReviewRow, newItem: LogReviewRow): Any = Unit
        }
    }
}
