package com.sza.fastmediasorter.ui.exchange.helpers

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemExchangeDeviceBinding
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords

/**
 * The devices of one account (5.2) with presence as words, never colour alone. The own device carries no
 * revoke button: it leaves the account through "Remove server", which also forgets the token.
 * S4348: the dialog keeps one adapter for its lifetime and the manager submit()s into it, so an emission
 * rebinds only the rows that changed instead of throwing away the holder pool and the scroll position.
 */
class ExchangeDeviceAdapter(
    private val context: Context,
    private val ownDeviceId: String,
    private val onDeviceClick: (SftpRendezvousDevice) -> Unit = {},
    private val onRevoke: (SftpRendezvousDevice, String) -> Unit,
) : ListAdapter<ExchangeDeviceAdapter.Row, ExchangeDeviceAdapter.Holder>(Diff) {

    data class Row(
        val device: SftpRendezvousDevice,
        val notice: ExchangeMessage?,
        val disambiguation: DeviceDisambiguation,
    )

    /** Bundles notices and duplicate-name cues into each row so revoking one duplicate rebinds the remaining row. */
    fun submit(devices: List<SftpRendezvousDevice>, notices: Map<String, ExchangeMessage>) {
        val nowMs = System.currentTimeMillis()
        val disambiguations = ExchangeTimeFormatter.disambiguateDevices(devices, ownDeviceId) { seenMs ->
            ExchangeTimeFormatter.formatLastSeen(context, seenMs, nowMs)
        }
        val rows = devices.map { device ->
            Row(
                device = device,
                notice = notices[device.deviceId],
                disambiguation = disambiguations[device.deviceId] ?: DeviceDisambiguation(false, null, null),
            )
        }
        submitList(rows)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemExchangeDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(private val binding: ItemExchangeDeviceBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: Row) {
            val itemContext = binding.root.context
            val device = row.device
            val disambiguation = row.disambiguation
            val own = device.deviceId == ownDeviceId
            val suffix = disambiguation.detailSuffix
            val baseName = if (own) {
                itemContext.getString(R.string.exchange_devices_device_this)
            } else {
                device.deviceName
            }
            // Item DA of DEVICE-EXCHANGE: a message of the shared table is shown whole, never joined with other text.
            val notice = row.notice
            binding.textExchangeDeviceName.text =
                if (notice != null && disambiguation.isDuplicateName && suffix.isNotEmpty()) {
                    "$baseName ($suffix)"
                } else {
                    baseName
                }
            val presence = itemContext.getString(
                if (device.isOnline) {
                    R.string.exchange_devices_device_online
                } else {
                    R.string.exchange_devices_device_offline
                }
            )
            val program = RemoteDeviceWords.program(itemContext, device.product)
            binding.textExchangeDeviceDetails.text = when {
                notice != null -> ExchangeMessageText.twoParts(itemContext, notice)
                device.isSharePaused -> formatDetail(itemContext.getString(R.string.exchange_share_paused), suffix)
                // Omit presence on the own row: listDirectory opens a stream, so the server reports it online.
                own -> formatDetail(program, suffix)
                else -> formatDetail(
                    itemContext.getString(
                        R.string.exchange_devices_device_details,
                        program,
                        presence,
                    ),
                    suffix,
                )
            }
            val revokeLabel = if (disambiguation.isDuplicateName && suffix.isNotEmpty()) {
                "${device.deviceName} ($suffix)"
            } else {
                device.deviceName
            }
            binding.layoutExchangeDeviceInfo.isClickable = !own
            binding.layoutExchangeDeviceInfo.isFocusable = !own
            binding.layoutExchangeDeviceInfo.setOnClickListener(
                if (own) null else { _ -> onDeviceClick(device) }
            )
            binding.btnExchangeDeviceRevoke.isVisible = !own
            binding.btnExchangeDeviceRevoke.contentDescription =
                itemContext.getString(R.string.exchange_devices_revoke_confirm_title, revokeLabel)
            binding.btnExchangeDeviceRevoke.setOnClickListener { onRevoke(device, revokeLabel) }
        }

        private fun formatDetail(base: String, suffix: String): String =
            if (suffix.isEmpty()) base else "$base - $suffix"
    }

    private object Diff : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean =
            oldItem.device.deviceId == newItem.device.deviceId

        override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean =
            oldItem == newItem
    }
}
