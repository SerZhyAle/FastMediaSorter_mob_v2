package com.sza.fastmediasorter.ui.exchange.helpers

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemLinkedComputerProgramBinding
import com.sza.fastmediasorter.databinding.ItemLinkedDeviceBinding
import com.sza.fastmediasorter.databinding.ItemLinkedOldRecordsHeaderBinding
import com.sza.fastmediasorter.domain.model.LinkedComputerCardUi
import com.sza.fastmediasorter.domain.model.LinkedDeviceRowUi
import com.sza.fastmediasorter.domain.model.MyDevicesPersonalUiState
import com.sza.fastmediasorter.ui.exchange.MyDevicesElementIds
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setContractElementId
import java.time.ZoneId

/**
 * Adapter rendering personal-mode computer cards (`my-device.<n>`), a foldable "Old records"
 * toggle, and P22 legacy-device rows (`my-devices-update-device`) in `MyDevicesActivity`.
 */
class LinkedDeviceAdapter(
    private val onOpenFiles: (LinkedDeviceRowUi) -> Unit,
    private val onControl: (LinkedDeviceRowUi) -> Unit,
    private val onRemove: (LinkedDeviceRowUi) -> Unit,
    private val section: Section = Section.ACTIVE,
) : ListAdapter<LinkedDeviceAdapter.ListItem, RecyclerView.ViewHolder>(DiffCallback) {

    enum class Section {
        ACTIVE,
        OLD_RECORDS,
    }

    sealed interface ListItem {
        val itemKey: String

        data class Computer(
            val card: LinkedComputerCardUi,
            val expanded: Boolean,
        ) : ListItem {
            override val itemKey: String get() = "computer:${card.stableKey}"
        }

        data class OldRecordsHeader(
            val count: Int,
            val expanded: Boolean,
        ) : ListItem {
            override val itemKey: String get() = "old-records-header"
        }

        data class Legacy(
            val row: LinkedDeviceRowUi,
        ) : ListItem {
            override val itemKey: String get() = "legacy:${row.entryIdentity}|${row.deviceId}"
        }
    }

    private val expandedComputerKeys = LinkedHashSet<String>()
    private var oldRecordsExpanded = false
    private var lastState: MyDevicesPersonalUiState? = null

    fun submitPersonalState(state: MyDevicesPersonalUiState) {
        lastState = state
        rebuildList()
    }

    private fun rebuildList() {
        val state = lastState ?: return
        submitList(buildItems(state, section, expandedComputerKeys, oldRecordsExpanded))
    }

    private fun toggleComputerExpanded(stableKey: String) {
        if (!expandedComputerKeys.add(stableKey)) {
            expandedComputerKeys.remove(stableKey)
        }
        rebuildList()
    }

    private fun toggleOldRecordsExpanded() {
        oldRecordsExpanded = !oldRecordsExpanded
        rebuildList()
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is ListItem.Computer -> VIEW_TYPE_COMPUTER
        is ListItem.OldRecordsHeader -> VIEW_TYPE_OLD_HEADER
        is ListItem.Legacy -> VIEW_TYPE_LEGACY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_OLD_HEADER -> OldRecordsHeaderHolder(
                ItemLinkedOldRecordsHeaderBinding.inflate(inflater, parent, false),
            )
            else -> ComputerCardHolder(
                ItemLinkedDeviceBinding.inflate(inflater, parent, false),
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is ListItem.Computer -> (holder as ComputerCardHolder).bindComputer(item.card, item.expanded)
            is ListItem.Legacy -> (holder as ComputerCardHolder).bindLegacy(item.row)
            is ListItem.OldRecordsHeader -> (holder as OldRecordsHeaderHolder).bind(item)
        }
    }

    inner class OldRecordsHeaderHolder(
        private val binding: ItemLinkedOldRecordsHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ListItem.OldRecordsHeader) {
            val context = binding.root.context
            binding.textOldRecordsTitle.text = context.getString(R.string.my_devices_old_records, item.count)
            binding.iconOldRecordsChevron.setImageResource(
                if (item.expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more,
            )
            binding.layoutOldRecordsToggle.setOnClickListener { toggleOldRecordsExpanded() }
        }
    }

    inner class ComputerCardHolder(
        private val binding: ItemLinkedDeviceBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bindLegacy(row: LinkedDeviceRowUi) {
            val context = binding.root.context
            binding.cardLinkedDevice.setContractElementId(null)
            binding.textLinkedDeviceName.text = row.deviceName
            binding.textLinkedDeviceSubtitle.text = buildLegacySubtitle(context, row)
            binding.btnLinkedDeviceExpand.isVisible = false
            binding.layoutLinkedDeviceHeader.setOnClickListener(null)
            binding.layoutLinkedDeviceHeader.isClickable = false
            binding.textLinkedDeviceNotice.isVisible = true
            binding.textLinkedDeviceNotice.setText(R.string.my_devices_update_device)
            binding.textLinkedDeviceNotice.setContractElementId(MyDevicesElementIds.UPDATE_DEVICE)
            binding.btnLinkedDeviceOpenFiles.isVisible = false
            binding.layoutLinkedDeviceDetails.isVisible = false
        }

        fun bindComputer(card: LinkedComputerCardUi, expanded: Boolean) {
            val context = binding.root.context
            val nowMs = System.currentTimeMillis()
            binding.cardLinkedDevice.setContractElementId(MyDevicesElementIds.device(card.oneBasedIndex))
            binding.textLinkedDeviceName.text = card.computerName
            binding.textLinkedDeviceSubtitle.text = buildComputerSubtitle(context, card, nowMs)

            val noticeRes = computerNoticeRes(card)
            binding.textLinkedDeviceNotice.setContractElementId(null)
            binding.textLinkedDeviceNotice.isVisible = noticeRes != null
            if (noticeRes != null) {
                binding.textLinkedDeviceNotice.setText(noticeRes)
            }

            binding.btnLinkedDeviceExpand.isVisible = true
            binding.btnLinkedDeviceExpand.setImageResource(
                if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more,
            )
            binding.btnLinkedDeviceExpand.contentDescription = context.getString(
                if (expanded) R.string.my_devices_hide_programs else R.string.my_devices_show_programs,
                card.computerName,
            )
            val toggleAction = { toggleComputerExpanded(card.stableKey) }
            binding.btnLinkedDeviceExpand.setOnClickListener { toggleAction() }
            binding.layoutLinkedDeviceHeader.isClickable = true
            binding.layoutLinkedDeviceHeader.setOnClickListener { toggleAction() }

            val storageProgram = card.primaryStorageProgram
            binding.btnLinkedDeviceOpenFiles.isVisible = storageProgram != null
            if (storageProgram != null) {
                binding.btnLinkedDeviceOpenFiles.setContractElementId(
                    MyDevicesElementIds.openFiles(card.oneBasedIndex),
                )
                binding.btnLinkedDeviceOpenFiles.contentDescription =
                    "${context.getString(R.string.my_devices_open_files)}: ${card.computerName}"
                binding.btnLinkedDeviceOpenFiles.setOnClickListener { onOpenFiles(storageProgram) }
            } else {
                binding.btnLinkedDeviceOpenFiles.setContractElementId(null)
                binding.btnLinkedDeviceOpenFiles.setOnClickListener(null)
            }

            binding.layoutLinkedDeviceDetails.isVisible = expanded
            if (expanded) {
                bindPrograms(card, nowMs)
            } else {
                binding.containerLinkedDevicePrograms.removeAllViews()
            }
        }

        private fun bindPrograms(card: LinkedComputerCardUi, nowMs: Long) {
            val container = binding.containerLinkedDevicePrograms
            val inflater = LayoutInflater.from(container.context)
            val context = container.context
            container.removeAllViews()
            card.programs.forEachIndexed { index, program ->
                val rowBinding = ItemLinkedComputerProgramBinding.inflate(inflater, container, false)
                val programLabel = program.product.takeIf(String::isNotBlank)
                    ?.let { RemoteDeviceWords.program(context, it) }
                    ?: program.deviceName
                rowBinding.textProgramTitle.text = programLabel
                rowBinding.textProgramPresence.text = buildPresence(
                    context = context,
                    isOnline = program.isOnline,
                    lastSeenMs = program.lastSeenMs,
                    supportsCommandV1 = program.supportsCommandV1,
                    nowMs = nowMs,
                )
                rowBinding.textProgramNotice.isVisible = program.keyChanged
                if (program.keyChanged) {
                    rowBinding.textProgramNotice.setText(R.string.my_devices_key_changed)
                }

                rowBinding.btnProgramControl.isVisible = !program.keyChanged
                if (index == 0) {
                    rowBinding.btnProgramControl.setContractElementId(
                        MyDevicesElementIds.control(card.oneBasedIndex),
                    )
                    rowBinding.btnProgramRemove.setContractElementId(
                        MyDevicesElementIds.remove(card.oneBasedIndex),
                    )
                }
                rowBinding.btnProgramControl.contentDescription =
                    "${context.getString(R.string.my_devices_control)}: ${program.deviceName}"
                rowBinding.btnProgramControl.setOnClickListener { onControl(program) }

                rowBinding.btnProgramRemove.contentDescription =
                    "${context.getString(R.string.my_devices_remove)}: ${program.deviceName}"
                rowBinding.btnProgramRemove.setOnClickListener { onRemove(program) }
                container.addView(rowBinding.root)
            }
        }

        private fun buildComputerSubtitle(
            context: Context,
            card: LinkedComputerCardUi,
            nowMs: Long,
        ): String {
            val presence = buildPresence(
                context = context,
                isOnline = card.isOnline,
                lastSeenMs = card.lastSeenMs,
                supportsCommandV1 = card.programs.any { it.supportsCommandV1 },
                nowMs = nowMs,
            )
            val isWindows = card.programs.any {
                it.platform.equals(WINDOWS_PLATFORM, ignoreCase = true) ||
                    it.product.endsWith(WINDOWS_PRODUCT_SUFFIX, ignoreCase = true)
            }
            val summary = buildStorageSummary(
                context = context,
                driveCount = card.driveCount,
                folderCount = card.folderCount,
                isWindows = isWindows,
            )
            return if (summary != null) "$presence, $summary" else presence
        }

        private fun buildLegacySubtitle(context: Context, row: LinkedDeviceRowUi): String {
            val presence = buildPresence(
                context = context,
                isOnline = row.isOnline,
                lastSeenMs = row.lastSeenMs,
                supportsCommandV1 = row.supportsCommandV1,
                nowMs = System.currentTimeMillis(),
            )
            val program = row.product.takeIf(String::isNotBlank)
                ?.let { RemoteDeviceWords.program(context, it) }
            return if (program != null) "$program - $presence" else presence
        }

        private fun buildPresence(
            context: Context,
            isOnline: Boolean,
            lastSeenMs: Long?,
            supportsCommandV1: Boolean,
            nowMs: Long,
        ): String = Companion.buildPresence(
            context = context,
            isOnline = isOnline,
            lastSeenMs = lastSeenMs,
            supportsCommandV1 = supportsCommandV1,
            nowMs = nowMs,
        )
    }

    private object DiffCallback : DiffUtil.ItemCallback<ListItem>() {
        override fun areItemsTheSame(oldItem: ListItem, newItem: ListItem): Boolean =
            oldItem.itemKey == newItem.itemKey

        override fun areContentsTheSame(oldItem: ListItem, newItem: ListItem): Boolean =
            oldItem == newItem
    }

    companion object {
        private const val VIEW_TYPE_COMPUTER = 0
        private const val VIEW_TYPE_OLD_HEADER = 1
        private const val VIEW_TYPE_LEGACY = 2
        private const val WINDOWS_PLATFORM = "windows"
        private const val WINDOWS_PRODUCT_SUFFIX = "-windows"

        internal fun buildStorageSummary(
            context: Context,
            driveCount: Int,
            folderCount: Int,
            isWindows: Boolean,
        ): String? = when {
            driveCount > 0 && folderCount > 0 -> {
                val drives = context.resources.getQuantityString(
                    R.plurals.my_devices_drives_count,
                    driveCount,
                    driveCount,
                )
                val folders = context.resources.getQuantityString(
                    R.plurals.my_devices_folders_count,
                    folderCount,
                    folderCount,
                )
                "$drives, $folders"
            }
            driveCount > 0 -> context.resources.getQuantityString(
                R.plurals.my_devices_drives_count,
                driveCount,
                driveCount,
            )
            folderCount > 0 && isWindows -> context.resources.getQuantityString(
                R.plurals.my_devices_folders_drives_not_open,
                folderCount,
                folderCount,
            )
            folderCount > 0 -> context.resources.getQuantityString(
                R.plurals.my_devices_folders_count,
                folderCount,
                folderCount,
            )
            else -> null
        }

        internal fun computerNoticeRes(card: LinkedComputerCardUi): Int? = when {
            card.hasKeyChanged -> R.string.my_devices_key_changed
            card.primaryStorageProgram == null -> R.string.my_devices_files_not_open
            else -> null
        }

        internal fun buildItems(
            state: MyDevicesPersonalUiState,
            section: Section,
            expandedComputerKeys: Set<String> = emptySet(),
            oldRecordsExpanded: Boolean = false,
        ): List<ListItem> {
            val items = mutableListOf<ListItem>()
            when (section) {
                Section.ACTIVE -> {
                    state.linkedComputers.forEach { card ->
                        items += ListItem.Computer(card, expanded = card.stableKey in expandedComputerKeys)
                    }
                }
                Section.OLD_RECORDS -> {
                    val oldCount = state.oldComputerRecords.size + state.legacyDevices.size
                    if (oldCount > 0) {
                        items += ListItem.OldRecordsHeader(count = oldCount, expanded = oldRecordsExpanded)
                        if (oldRecordsExpanded) {
                            state.oldComputerRecords.forEach { card ->
                                items += ListItem.Computer(card, expanded = card.stableKey in expandedComputerKeys)
                            }
                            state.legacyDevices.forEach { row ->
                                items += ListItem.Legacy(row)
                            }
                        }
                    }
                }
            }
            return items
        }

        internal fun buildPresence(
            context: Context,
            isOnline: Boolean,
            lastSeenMs: Long?,
            supportsCommandV1: Boolean,
            nowMs: Long,
            zone: ZoneId = ZoneId.systemDefault(),
        ): String = when {
            isOnline -> context.getString(R.string.external_control_online)
            lastSeenMs != null -> ExchangeTimeFormatter.formatOfflinePresence(
                context = context,
                lastSeenMs = lastSeenMs,
                supportsCommandV1 = supportsCommandV1,
                nowMs = nowMs,
                zone = zone,
            )
            else -> context.getString(R.string.exchange_devices_device_offline)
        }
    }
}
