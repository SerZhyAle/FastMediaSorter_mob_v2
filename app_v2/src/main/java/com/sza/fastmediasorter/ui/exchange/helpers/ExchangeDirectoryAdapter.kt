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
import com.sza.fastmediasorter.databinding.ItemExchangeDirectoryCardBinding
import com.sza.fastmediasorter.databinding.ItemExchangeDirectoryRowBinding
import com.sza.fastmediasorter.domain.model.ExchangeAttachmentState
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeResourceAccess
import com.sza.fastmediasorter.ui.exchange.ExchangeDirectoryRow
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords

/**
 * The rows of "From my devices": one card per computer or phone matching "My devices", with presence in words,
 * drive count, and direct tap-to-open rows for attached drives. A protected resource names its PIN in words;
 * an attached one waiting for its PIN opens the prompt; unattached attachable resources keep their checkboxes.
 */
class ExchangeDirectoryAdapter(
    private val onToggle: (ExchangeDirectoryRow.Resource, Boolean) -> Unit,
    private val onPinNeeded: (ExchangeDirectoryRow.Resource) -> Unit,
    private val onOpenResource: (Long) -> Unit,
    private val driveChannelOn: Boolean,
    private val onToggleSource: (String) -> Unit = {},
) : ListAdapter<ExchangeDirectoryRow, RecyclerView.ViewHolder>(Diff) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is ExchangeDirectoryRow.ComputerCard -> VIEW_TYPE_CARD
        else -> VIEW_TYPE_ROW
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_CARD) {
            CardHolder(ItemExchangeDirectoryCardBinding.inflate(inflater, parent, false))
        } else {
            RowHolder(ItemExchangeDirectoryRowBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is ExchangeDirectoryRow.ComputerCard -> (holder as CardHolder).bind(row)
            else -> (holder as RowHolder).bind(row)
        }
    }

    inner class CardHolder(
        private val binding: ItemExchangeDirectoryCardBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(card: ExchangeDirectoryRow.ComputerCard) {
            val context = binding.root.context
            binding.textDirectoryComputerName.text = card.computerName
            binding.textDirectoryComputerSubtitle.text = buildComputerSubtitle(
                context = context,
                card = card,
                nowMs = System.currentTimeMillis(),
            )
            val container = binding.containerDirectoryComputerResources
            container.removeAllViews()
            if (card.resources.isEmpty()) {
                binding.textDirectoryComputerEmpty.isVisible = true
                binding.textDirectoryComputerEmpty.setText(
                    if (RemoteDeviceWords.isWindowsProduct(card.product)) {
                        R.string.exchange_directory_device_empty_computer
                    } else {
                        R.string.exchange_directory_device_empty_device
                    }
                )
            } else {
                binding.textDirectoryComputerEmpty.isVisible = false
                val inflater = LayoutInflater.from(context)
                card.resources.forEach { resource ->
                    val rowBinding = ItemExchangeDirectoryRowBinding.inflate(inflater, container, false)
                    bindResourceInto(rowBinding, resource)
                    container.addView(rowBinding.root)
                }
            }
        }
    }

    inner class RowHolder(
        private val binding: ItemExchangeDirectoryRowBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ExchangeDirectoryRow) {
            val context = binding.root.context
            resetRow(binding)
            when (row) {
                is ExchangeDirectoryRow.SourceHeader -> bindSourceHeader(context, row)
                is ExchangeDirectoryRow.Resource -> bindResourceInto(binding, row)
                ExchangeDirectoryRow.AttachedHeader ->
                    bindHeader(context.getString(R.string.exchange_directory_attached_section))
                is ExchangeDirectoryRow.Attached -> bindAttached(context, row)
                is ExchangeDirectoryRow.ComputerCard -> Unit
            }
        }

        private fun bindSourceHeader(context: Context, row: ExchangeDirectoryRow.SourceHeader) {
            val title = if (row.isDrive) context.getString(R.string.google_drive) else row.label ?: row.sourceKey
            bindHeader(title)
            if (row.collapsible) {
                val summary = context.resources.getQuantityString(
                    R.plurals.exchange_directory_offline_account_devices,
                    row.hiddenDeviceCount,
                    row.hiddenDeviceCount,
                )
                binding.textExchangeDirectoryDetails.text = summary
                binding.textExchangeDirectoryDetails.isVisible = true
                binding.iconExchangeDirectoryChevron.setImageResource(
                    if (row.expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more,
                )
                binding.iconExchangeDirectoryChevron.isVisible = true
                binding.rowExchangeDirectory.isClickable = true
                binding.rowExchangeDirectory.isFocusable = true
                binding.rowExchangeDirectory.contentDescription = "$title, $summary"
                binding.rowExchangeDirectory.setOnClickListener { onToggleSource(row.sourceKey) }
            }
        }

        private fun bindHeader(title: String) {
            binding.textExchangeDirectoryTitle.text = title
            binding.textExchangeDirectoryTitle.setTypeface(null, Typeface.BOLD)
            binding.textExchangeDirectoryDetails.text = null
            binding.textExchangeDirectoryDetails.isVisible = false
        }

        private fun bindAttached(context: Context, row: ExchangeDirectoryRow.Attached) {
            binding.textExchangeDirectoryTitle.text = row.name
            binding.textExchangeDirectoryDetails.text = context.getString(stateText(row.state))
            binding.textExchangeDirectoryDetails.isVisible = true
            val localId = row.localId
            if (localId != null && row.state != ExchangeAttachmentState.NO_LONGER_PUBLISHED) {
                binding.iconExchangeDirectory.setImageResource(R.drawable.ic_folder)
                binding.iconExchangeDirectory.isVisible = true
                binding.iconExchangeDirectoryChevron.isVisible = true
                binding.rowExchangeDirectory.isClickable = true
                binding.rowExchangeDirectory.isFocusable = true
                binding.rowExchangeDirectory.contentDescription =
                    "${context.getString(R.string.my_devices_open_files)}: ${row.name}"
                binding.rowExchangeDirectory.setOnClickListener { onOpenResource(localId) }
            }
        }
    }

    private fun resetRow(binding: ItemExchangeDirectoryRowBinding) {
        val verticalPad = binding.root.context.resources.getDimensionPixelSize(R.dimen.margin_small)
        binding.rowExchangeDirectory.setPaddingRelative(0, verticalPad, 0, verticalPad)
        binding.rowExchangeDirectory.setOnClickListener(null)
        binding.rowExchangeDirectory.isClickable = false
        binding.rowExchangeDirectory.isFocusable = false
        binding.rowExchangeDirectory.contentDescription = null
        binding.checkExchangeDirectory.isVisible = false
        binding.iconExchangeDirectory.isVisible = false
        binding.iconExchangeDirectoryChevron.setImageResource(R.drawable.ic_chevron_right)
        binding.iconExchangeDirectoryChevron.isVisible = false
        binding.textExchangeDirectoryTitle.isVisible = true
        binding.textExchangeDirectoryTitle.setTypeface(null, Typeface.NORMAL)
        binding.textExchangeDirectoryHint.text = null
        binding.textExchangeDirectoryHint.isVisible = false
        binding.textExchangeDirectoryDetails.text = null
        binding.textExchangeDirectoryDetails.isVisible = true
    }

    private fun bindResourceInto(
        binding: ItemExchangeDirectoryRowBinding,
        row: ExchangeDirectoryRow.Resource,
    ) {
        val context = binding.root.context
        resetRow(binding)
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
        when {
            row.canOpen -> bindOpenableResource(context, binding, row, name)
            row.asksPin -> bindPinResource(context, binding, row)
            row.checkable -> bindCheckableResource(context, binding, row)
            else -> bindUnavailableResource(context, binding, row)
        }
    }

    private fun bindOpenableResource(
        context: Context,
        binding: ItemExchangeDirectoryRowBinding,
        row: ExchangeDirectoryRow.Resource,
        name: String,
    ) {
        binding.iconExchangeDirectory.setImageResource(R.drawable.ic_folder)
        binding.iconExchangeDirectory.isVisible = true
        binding.iconExchangeDirectoryChevron.isVisible = true
        if (!row.item.online) {
            binding.textExchangeDirectoryDetails.isVisible = true
            binding.textExchangeDirectoryDetails.setText(
                if (row.item.paused) R.string.exchange_share_paused else R.string.exchange_directory_resource_offline
            )
        } else {
            binding.textExchangeDirectoryDetails.isVisible = false
        }
        binding.rowExchangeDirectory.isClickable = true
        binding.rowExchangeDirectory.isFocusable = true
        binding.rowExchangeDirectory.contentDescription =
            "${context.getString(R.string.my_devices_open_files)}: $name"
        binding.rowExchangeDirectory.setOnClickListener { row.attachedResourceId?.let(onOpenResource) }
    }

    private fun bindPinResource(
        context: Context,
        binding: ItemExchangeDirectoryRowBinding,
        row: ExchangeDirectoryRow.Resource,
    ) {
        binding.iconExchangeDirectory.setImageResource(R.drawable.ic_lock)
        binding.iconExchangeDirectory.isVisible = true
        binding.iconExchangeDirectoryChevron.isVisible = true
        binding.textExchangeDirectoryDetails.isVisible = true
        binding.textExchangeDirectoryDetails.text = context.getString(resourceText(row))
        binding.rowExchangeDirectory.isClickable = true
        binding.rowExchangeDirectory.isFocusable = true
        binding.rowExchangeDirectory.setOnClickListener { onPinNeeded(row) }
    }

    private fun bindCheckableResource(
        context: Context,
        binding: ItemExchangeDirectoryRowBinding,
        row: ExchangeDirectoryRow.Resource,
    ) {
        binding.checkExchangeDirectory.isVisible = true
        binding.checkExchangeDirectory.isChecked = row.checked
        binding.checkExchangeDirectory.isEnabled = true
        binding.textExchangeDirectoryDetails.isVisible = true
        binding.textExchangeDirectoryDetails.text = context.getString(resourceText(row))
        binding.rowExchangeDirectory.isClickable = true
        binding.rowExchangeDirectory.isFocusable = true
        binding.rowExchangeDirectory.setOnClickListener { onToggle(row, !row.checked) }
    }

    private fun bindUnavailableResource(
        context: Context,
        binding: ItemExchangeDirectoryRowBinding,
        row: ExchangeDirectoryRow.Resource,
    ) {
        binding.iconExchangeDirectory.setImageResource(R.drawable.ic_folder)
        binding.iconExchangeDirectory.isVisible = true
        binding.textExchangeDirectoryDetails.isVisible = true
        binding.textExchangeDirectoryDetails.text = context.getString(resourceText(row))
    }

    private fun buildComputerSubtitle(
        context: Context,
        card: ExchangeDirectoryRow.ComputerCard,
        nowMs: Long,
    ): String {
        // Item DA of DEVICE-EXCHANGE: a message of the shared table is shown whole, never joined with other text.
        if (card.paused) {
            return context.getString(R.string.exchange_share_paused)
        }
        val presence = LinkedDeviceAdapter.buildPresence(
            context = context,
            isOnline = card.online,
            lastSeenMs = card.lastSeenMs,
            supportsCommandV1 = card.supportsCommandV1,
            nowMs = nowMs,
        )
        val driveCount = card.resources.count { it.item.record.isDrive }
        val folderCount = card.resources.count { !it.item.record.isDrive }
        val summary = LinkedDeviceAdapter.buildStorageSummary(
            context = context,
            driveCount = driveCount,
            folderCount = folderCount,
            isWindows = card.isWindows,
        )
        return if (summary != null) "$presence, $summary" else presence
    }

    private fun stateText(state: ExchangeAttachmentState): Int = when (state) {
        ExchangeAttachmentState.NO_LONGER_PUBLISHED -> R.string.exchange_directory_no_longer_published
        ExchangeAttachmentState.UNAVAILABLE -> R.string.exchange_directory_unavailable
        ExchangeAttachmentState.AVAILABLE -> R.string.exchange_directory_resource_attached
    }

    private object Diff : DiffUtil.ItemCallback<ExchangeDirectoryRow>() {
        override fun areItemsTheSame(oldItem: ExchangeDirectoryRow, newItem: ExchangeDirectoryRow): Boolean = when {
            oldItem is ExchangeDirectoryRow.SourceHeader && newItem is ExchangeDirectoryRow.SourceHeader ->
                oldItem.sourceKey == newItem.sourceKey
            oldItem is ExchangeDirectoryRow.ComputerCard && newItem is ExchangeDirectoryRow.ComputerCard ->
                oldItem.stableKey == newItem.stableKey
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
        private const val VIEW_TYPE_CARD = 0
        private const val VIEW_TYPE_ROW = 1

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
