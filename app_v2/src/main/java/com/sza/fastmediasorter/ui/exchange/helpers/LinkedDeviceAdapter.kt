package com.sza.fastmediasorter.ui.exchange.helpers

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemLinkedDeviceBinding
import com.sza.fastmediasorter.domain.model.LinkedDeviceRowUi
import com.sza.fastmediasorter.ui.exchange.MyDevicesElementIds
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setContractElementId

/**
 * Adapter rendering personal-mode linked device rows (`my-device.<n>`) and P22 legacy-device rows
 * (`my-devices-update-device`) in `MyDevicesActivity` (`WINDOW.md` 0.29 section 4a).
 */
class LinkedDeviceAdapter(
    private val onOpenFiles: (LinkedDeviceRowUi) -> Unit,
    private val onControl: (LinkedDeviceRowUi) -> Unit,
    private val onRemove: (LinkedDeviceRowUi) -> Unit,
) : ListAdapter<LinkedDeviceRowUi, LinkedDeviceAdapter.Holder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemLinkedDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class Holder(
        private val binding: ItemLinkedDeviceBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: LinkedDeviceRowUi) {
            val context = binding.root.context
            binding.textLinkedDeviceName.text = row.deviceName
            binding.textLinkedDeviceSubtitle.text = buildSubtitle(row)

            if (row.needsProgramUpdate) {
                binding.cardLinkedDevice.setContractElementId(null)
                binding.textLinkedDeviceNotice.isVisible = true
                binding.textLinkedDeviceNotice.setText(R.string.my_devices_update_device)
                binding.textLinkedDeviceNotice.setContractElementId(MyDevicesElementIds.UPDATE_DEVICE)
                binding.layoutLinkedDeviceActions.isVisible = false
                return
            }

            binding.cardLinkedDevice.setContractElementId(MyDevicesElementIds.device(row.oneBasedIndex))
            binding.textLinkedDeviceNotice.setContractElementId(null)
            binding.textLinkedDeviceNotice.isVisible = row.keyChanged
            if (row.keyChanged) {
                binding.textLinkedDeviceNotice.setText(R.string.my_devices_key_changed)
            }
            binding.layoutLinkedDeviceActions.isVisible = true

            binding.btnLinkedDeviceOpenFiles.isVisible = row.offersStorage
            binding.btnLinkedDeviceOpenFiles.setContractElementId(MyDevicesElementIds.openFiles(row.oneBasedIndex))
            binding.btnLinkedDeviceOpenFiles.contentDescription =
                "${context.getString(R.string.my_devices_open_files)}: ${row.deviceName}"
            binding.btnLinkedDeviceOpenFiles.setOnClickListener { onOpenFiles(row) }

            binding.btnLinkedDeviceControl.isVisible = !row.keyChanged
            binding.btnLinkedDeviceControl.setContractElementId(MyDevicesElementIds.control(row.oneBasedIndex))
            binding.btnLinkedDeviceControl.contentDescription =
                "${context.getString(R.string.my_devices_control)}: ${row.deviceName}"
            binding.btnLinkedDeviceControl.setOnClickListener { onControl(row) }

            binding.btnLinkedDeviceRemove.isVisible = true
            binding.btnLinkedDeviceRemove.setContractElementId(MyDevicesElementIds.remove(row.oneBasedIndex))
            binding.btnLinkedDeviceRemove.contentDescription =
                "${context.getString(R.string.my_devices_remove)}: ${row.deviceName}"
            binding.btnLinkedDeviceRemove.setOnClickListener { onRemove(row) }
        }

        private fun buildSubtitle(row: LinkedDeviceRowUi): String {
            val context = binding.root.context
            val nowMs = System.currentTimeMillis()
            val presence = when {
                row.isOnline -> context.getString(R.string.external_control_online)
                row.lastSeenMs != null -> {
                    val formatted = ExchangeTimeFormatter.formatLastSeen(context, row.lastSeenMs, nowMs)
                    if (row.supportsCommandV1) {
                        context.getString(R.string.external_control_offline_since, formatted)
                    } else {
                        context.getString(R.string.external_control_last_seen, formatted)
                    }
                }
                else -> context.getString(R.string.exchange_devices_device_offline)
            }
            val program = row.product.takeIf(String::isNotBlank)
                ?.let { RemoteDeviceWords.program(context, it) }
            return if (program != null) "$program - $presence" else presence
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<LinkedDeviceRowUi>() {
        override fun areItemsTheSame(oldItem: LinkedDeviceRowUi, newItem: LinkedDeviceRowUi): Boolean =
            oldItem.entryIdentity == newItem.entryIdentity && oldItem.deviceId == newItem.deviceId

        override fun areContentsTheSame(oldItem: LinkedDeviceRowUi, newItem: LinkedDeviceRowUi): Boolean =
            oldItem == newItem
    }
}
