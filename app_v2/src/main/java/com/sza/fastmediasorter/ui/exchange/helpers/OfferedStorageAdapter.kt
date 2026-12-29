package com.sza.fastmediasorter.ui.exchange.helpers

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.fastmediasorter.databinding.ItemOfferedStorageBinding
import com.sza.fastmediasorter.ui.exchange.OfferedStorageElementIds
import com.sza.fastmediasorter.ui.exchange.OfferedStorageRowUi
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setContractElementId

/**
 * Renders `offered-entry.<n>` rows with immediate local actions (`read-only`, `rename`, `remove`).
 * Rebinds contract element IDs whenever row indices change after a removal or addition.
 */
internal class OfferedStorageAdapter(
    private val onReadOnlyChanged: (OfferedEntry, Boolean) -> Unit,
    private val onRenameClicked: (OfferedEntry) -> Unit,
    private val onRemoveClicked: (OfferedEntry) -> Unit,
) : ListAdapter<OfferedStorageRowUi, OfferedStorageAdapter.ViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemOfferedStorageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemOfferedStorageBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: OfferedStorageRowUi) {
            val entry = row.entry
            val index = row.oneBasedIndex
            val readOnlyLabel = binding.root.context.getString(com.sza.fastmediasorter.R.string.offered_read_only)
            binding.textOfferedEntryName.text = entry.name
            binding.textOfferedEntryPath.text = entry.path
            binding.root.setContractElementId(OfferedStorageElementIds.entry(index))
            binding.switchOfferedReadOnly.setContractElementId(OfferedStorageElementIds.readOnly(index))
            binding.btnOfferedRename.setContractElementId(OfferedStorageElementIds.rename(index))
            binding.btnOfferedRemove.setContractElementId(OfferedStorageElementIds.remove(index))
            binding.switchOfferedReadOnly.setHugsTextContent(true)
            binding.switchOfferedReadOnly.setTitle(readOnlyLabel)
            binding.switchOfferedReadOnly.setCheckedSilently(entry.readOnly)
            binding.switchOfferedReadOnly.setOnCheckedChangeListener { isChecked ->
                onReadOnlyChanged(entry, isChecked)
            }
            binding.btnOfferedRename.setOnClickListener { onRenameClicked(entry) }
            binding.btnOfferedRemove.setOnClickListener { onRemoveClicked(entry) }
            binding.switchOfferedReadOnly.contentDescription = "${entry.name}, $readOnlyLabel"
            binding.btnOfferedRename.contentDescription = "${binding.btnOfferedRename.text}: ${entry.name}"
            binding.btnOfferedRemove.contentDescription = "${binding.btnOfferedRemove.text}: ${entry.name}"
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<OfferedStorageRowUi>() {
        override fun areItemsTheSame(oldItem: OfferedStorageRowUi, newItem: OfferedStorageRowUi): Boolean =
            oldItem.entry.id == newItem.entry.id

        override fun areContentsTheSame(oldItem: OfferedStorageRowUi, newItem: OfferedStorageRowUi): Boolean =
            oldItem == newItem
    }
}
