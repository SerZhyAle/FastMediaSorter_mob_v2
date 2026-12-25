package com.sza.fastmediasorter.ui.exchange.helpers

import android.content.Context
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemExchangeDirectoryRowBinding
import com.sza.fastmediasorter.domain.model.ExchangeAttachmentState
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeResourceAccess
import com.sza.fastmediasorter.ui.exchange.ExchangeDirectoryRow
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords

/**
 * The rows of "From my devices": a device line with presence in words, never colour alone (S4116 3.3), then its
 * resources with a mark for those that can be attached, then the attached resources the listing no longer shows.
 * A protected resource names its PIN in words (S4201); an attached one that waits for its PIN opens the prompt.
 * S4348: the dialog keeps one adapter for its lifetime and the manager submitList()s into it, so an emission
 * rebinds only the rows that changed instead of throwing away the holder pool and the scroll position.
 */
class ExchangeDirectoryAdapter(
    private val onToggle: (ExchangeDirectoryRow.Resource, Boolean) -> Unit,
    private val onPinNeeded: (ExchangeDirectoryRow.Resource) -> Unit,
    private val driveChannelOn: Boolean,
) : ListAdapter<ExchangeDirectoryRow, ExchangeDirectoryAdapter.Holder>(Diff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemExchangeDirectoryRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(private val binding: ItemExchangeDirectoryRowBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ExchangeDirectoryRow) {
            val context = binding.root.context
            binding.rowExchangeDirectory.setOnClickListener(null)
            binding.rowExchangeDirectory.isClickable = false
            binding.rowExchangeDirectory.isFocusable = false
            binding.checkExchangeDirectory.isVisible = false
            binding.textExchangeDirectoryTitle.setTypeface(null, Typeface.NORMAL)
            binding.textExchangeDirectoryHint.text = null
            binding.textExchangeDirectoryHint.isVisible = false
            binding.textExchangeDirectoryDetails.isVisible = true
            when (row) {
                is ExchangeDirectoryRow.SourceHeader -> bindHeader(
                    if (row.isDrive) context.getString(R.string.google_drive) else row.label ?: row.sourceKey
                )
                is ExchangeDirectoryRow.Device -> bindDevice(context, row)
                is ExchangeDirectoryRow.Resource -> bindResource(context, row)
                ExchangeDirectoryRow.AttachedHeader ->
                    bindHeader(context.getString(R.string.exchange_directory_attached_section))
                is ExchangeDirectoryRow.Attached -> {
                    binding.textExchangeDirectoryTitle.text = row.name
                    binding.textExchangeDirectoryDetails.text = context.getString(stateText(row.state))
                }
            }
        }

        private fun bindHeader(title: String) {
            binding.textExchangeDirectoryTitle.text = title
            binding.textExchangeDirectoryTitle.setTypeface(null, Typeface.BOLD)
            binding.textExchangeDirectoryDetails.text = null
            binding.textExchangeDirectoryDetails.isVisible = false
        }

        private fun bindDevice(context: Context, row: ExchangeDirectoryRow.Device) {
            bindHeader(row.title)
            binding.textExchangeDirectoryDetails.isVisible = true
            // Item DA of DEVICE-EXCHANGE: a message of the shared table is shown whole, never joined with other text.
            if (row.paused) {
                binding.textExchangeDirectoryDetails.setText(R.string.exchange_share_paused)
                return
            }
            val presence = context.getString(
                if (row.online) R.string.exchange_devices_device_online else R.string.exchange_devices_device_offline
            )
            binding.textExchangeDirectoryDetails.text = row.product
                ?.let {
                    context.getString(
                        R.string.exchange_devices_device_details,
                        RemoteDeviceWords.program(context, it),
                        presence,
                    )
                }
                ?: presence
        }

        private fun bindResource(context: Context, row: ExchangeDirectoryRow.Resource) {
            val name = row.item.record.name
            // S4231: a resource only the Drive record lists is named with its path; the status line is a
            // message of the shared table and stays whole (item DA).
            val driveOnly = driveChannelOn && row.item.sourceKey == ExchangeDirectorySource.DRIVE_SOURCE
            binding.textExchangeDirectoryTitle.text =
                if (driveOnly) context.getString(R.string.drive_channel_browse_title, name) else name
            val hint = row.disambiguationHint?.takeIf { it.isNotBlank() }
            if (hint != null) {
                binding.textExchangeDirectoryHint.text =
                    context.getString(R.string.exchange_directory_similar_folder_hint, hint)
                binding.textExchangeDirectoryHint.isVisible = true
            }
            binding.textExchangeDirectoryDetails.text = context.getString(resourceText(row))
            binding.checkExchangeDirectory.isVisible = true
            binding.checkExchangeDirectory.isChecked = row.attached || row.checked
            binding.checkExchangeDirectory.isEnabled = row.checkable
            if (!row.checkable && !row.asksPin) return
            binding.rowExchangeDirectory.isClickable = true
            binding.rowExchangeDirectory.isFocusable = true
            binding.rowExchangeDirectory.setOnClickListener {
                if (row.asksPin) onPinNeeded(row) else onToggle(row, !row.checked)
            }
        }

        private fun stateText(state: ExchangeAttachmentState): Int = when (state) {
            ExchangeAttachmentState.NO_LONGER_PUBLISHED -> R.string.exchange_directory_no_longer_published
            ExchangeAttachmentState.UNAVAILABLE -> R.string.exchange_directory_unavailable
            ExchangeAttachmentState.AVAILABLE -> R.string.exchange_directory_resource_attached
        }
    }

    private object Diff : DiffUtil.ItemCallback<ExchangeDirectoryRow>() {
        override fun areItemsTheSame(oldItem: ExchangeDirectoryRow, newItem: ExchangeDirectoryRow): Boolean = when {
            oldItem is ExchangeDirectoryRow.SourceHeader && newItem is ExchangeDirectoryRow.SourceHeader ->
                oldItem.sourceKey == newItem.sourceKey
            oldItem is ExchangeDirectoryRow.Device && newItem is ExchangeDirectoryRow.Device ->
                if (oldItem.deviceId.isNotEmpty() || newItem.deviceId.isNotEmpty()) {
                    oldItem.sourceKey == newItem.sourceKey && oldItem.deviceId == newItem.deviceId
                } else {
                    oldItem.title == newItem.title
                }
            oldItem is ExchangeDirectoryRow.Resource && newItem is ExchangeDirectoryRow.Resource ->
                oldItem.binding == newItem.binding
            oldItem is ExchangeDirectoryRow.Attached && newItem is ExchangeDirectoryRow.Attached ->
                oldItem.name == newItem.name
            else -> oldItem == newItem
        }

        override fun areContentsTheSame(oldItem: ExchangeDirectoryRow, newItem: ExchangeDirectoryRow): Boolean =
            oldItem == newItem
    }

    companion object {
        // Offline server records omit `access` by contract (DEVICE-EXCHANGE 6.2/7.9), so offline presence must
        // be checked before `NO_ACCESS` to avoid falsely claiming the device withholds its address.
        internal fun resourceText(row: ExchangeDirectoryRow.Resource): Int {
            val access = row.item.access
            val online = row.item.online
            val sealNotice = row.item.sealNotice
            return when {
                row.asksPin -> R.string.exchange_directory_resource_pin_needed
                row.attached -> R.string.exchange_directory_resource_attached
                row.awaitingSealRefresh -> R.string.exchange_directory_resource_waiting_keys
                sealNotice != null -> ExchangeMessageText.what(sealNotice)
                access == ExchangeResourceAccess.PIN_LOCKED ->
                    ExchangeMessageText.what(ExchangeMessage.PROTECTION_UNSUPPORTED)
                !online && row.item.paused -> R.string.exchange_share_paused
                !online -> R.string.exchange_directory_resource_offline
                access == ExchangeResourceAccess.NO_ACCESS -> R.string.exchange_directory_resource_no_access
                access == ExchangeResourceAccess.PIN_NO_ACCESS && row.signInNeeded ->
                    R.string.exchange_directory_resource_pin_sign_in
                access == ExchangeResourceAccess.PIN_NO_ACCESS -> R.string.exchange_directory_resource_no_access
                access == ExchangeResourceAccess.PIN_REQUIRED ->
                    ExchangeMessageText.what(ExchangeMessage.RESOURCE_LOCKED)
                else -> R.string.exchange_devices_device_online
            }
        }
    }
}
