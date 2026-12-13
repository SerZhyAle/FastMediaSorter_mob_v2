package com.sza.fastmediasorter.ui.remotecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.notification.RemoteCommandConsentNotifier
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteGrantChangePlan
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectory
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectoryManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

internal data class ExternalControlUndoState(
    val changedCount: Int,
    val snapshots: Map<String, RemoteControllerGrant?>,
)

internal data class ExternalControlState(
    val listening: Boolean = false,
    val directory: ExternalControlDirectory = ExternalControlDirectory(),
    val grants: List<RemoteControllerGrant> = emptyList(),
    val failedRows: Set<String> = emptySet(),
    val commands: List<RemoteVerbSpec> = emptyList(),
    val showRefusalOffer: Boolean = false,
    val newDeviceOffer: SftpRendezvousDevice? = null,
    val selectedDeviceId: String? = null,
    val undoState: ExternalControlUndoState? = null,
    val tableSaveFailed: Boolean = false,
)

@HiltViewModel
internal class ExternalControlViewModel @Inject constructor(
    private val manage: ManageRemoteControlUseCase,
    directoryManager: ExternalControlDirectoryManager,
    private val consent: RemoteCommandConsentNotifier,
    private val handlers: Set<@JvmSuppressWildcards RemoteVerbHandler>,
) : ViewModel() {
    private val writes = Mutex()
    private val failedRows = MutableStateFlow<Set<String>>(emptySet())
    private val availableCommands = MutableStateFlow(currentAvailableCommands())
    private val selectedDeviceId = MutableStateFlow<String?>(null)
    private val undoState = MutableStateFlow<ExternalControlUndoState?>(null)
    private val tableSaveFailed = MutableStateFlow(false)
    private var pickerInitialized = false

    private val offerInputs = combine(
        manage.recentLog,
        manage.refusalReofferDismissed,
        manage.optedInViaPrompt,
        manage.offeredDeviceIds,
    ) { recent, refusalDismissed, optedIn, offeredIds ->
        OfferInputs(
            hasRefusal = recent.any { it.reason == RemoteCommandAnswer.REASON_NOT_PERMITTED },
            refusalDismissed = refusalDismissed,
            optedIn = optedIn,
            offeredIds = offeredIds,
        )
    }

    private val coreState = combine(
        manage.listening,
        directoryManager.observe(),
        manage.grants,
        failedRows,
        availableCommands,
        ::ExternalControlState,
    )

    // Observed with listening off too: the controller sections list targets whatever this phone itself accepts.
    val state = combine(
        coreState,
        offerInputs,
        selectedDeviceId,
        undoState,
        tableSaveFailed,
    ) { core, offers, pickedId, undo, saveFailed ->
        val showRefusalOffer = !core.listening && !offers.refusalDismissed && offers.hasRefusal
        val grantsById = core.grants.associateBy(RemoteControllerGrant::deviceId)
        val newDeviceOffer = if (core.listening && offers.optedIn) {
            core.directory.devices.firstOrNull {
                val allowed = grantsById[it.deviceId]?.isAllowed(core.commands) == true
                !allowed && it.deviceId !in offers.offeredIds
            }
        } else {
            null
        }
        val effectivePickerId = resolvePickerDeviceId(core, grantsById, pickedId)
        core.copy(
            showRefusalOffer = showRefusalOffer,
            newDeviceOffer = newDeviceOffer,
            selectedDeviceId = effectivePickerId,
            undoState = undo,
            tableSaveFailed = saveFailed,
        )
    }
        .onEach(::removeInvalidGrants)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), ExternalControlState())

    val request = consent.prompt
    val log = manage.recentLog
    val lastView = manage.lastView

    fun setLastView(view: String) {
        viewModelScope.launch {
            try {
                manage.setLastView(view)
            } catch (error: IOException) {
                Timber.w(error, "Could not save External control view")
            }
        }
    }

    private fun resolvePickerDeviceId(
        core: ExternalControlState,
        grantsById: Map<String, RemoteControllerGrant>,
        pickedId: String?,
    ): String? {
        val devices = core.directory.devices
        if (!core.listening || devices.isEmpty()) return pickedId
        val listedIds = devices.map(SftpRendezvousDevice::deviceId)
        val nextId = when {
            !pickerInitialized -> {
                pickerInitialized = true
                RemoteCommandGrantTable.initialPickerDeviceId(listedIds, grantsById, core.commands)
                    .also { selectedDeviceId.value = it }
            }
            pickedId != null && pickedId !in listedIds -> {
                RemoteCommandGrantTable.initialPickerDeviceId(listedIds, grantsById, core.commands)
                    .also { selectedDeviceId.value = it }
            }
            else -> pickedId
        }
        return nextId
    }

    fun refreshCommands() {
        availableCommands.value = currentAvailableCommands()
    }

    private fun currentAvailableCommands(): List<RemoteVerbSpec> =
        handlers.filter { it.available() }.map(RemoteVerbHandler::spec).sortedBy { it.name }

    fun setListening(on: Boolean) {
        if (!on) {
            undoState.value = null
            tableSaveFailed.value = false
        }
        write(LISTENING) { manage.setListening(on) }
    }

    fun selectDevice(deviceId: String?) {
        pickerInitialized = true
        selectedDeviceId.value = deviceId
    }

    fun applyGrantPlan(plan: RemoteGrantChangePlan) {
        if (plan.updates.isEmpty()) return
        viewModelScope.launch {
            writes.withLock {
                tableSaveFailed.value = false
                try {
                    manage.applyCommandLevels(plan.updates)
                    undoState.value = if (plan.undoable && plan.changedCellCount > 0) {
                        ExternalControlUndoState(plan.changedCellCount, plan.beforeSnapshots)
                    } else {
                        null
                    }
                } catch (error: IOException) {
                    Timber.w(error, "Could not save an External control decision")
                    tableSaveFailed.value = true
                }
            }
        }
    }

    fun undoLastChange() {
        val currentUndo = undoState.value ?: return
        viewModelScope.launch {
            writes.withLock {
                tableSaveFailed.value = false
                try {
                    manage.restoreGrants(currentUndo.snapshots)
                    undoState.value = null
                } catch (error: IOException) {
                    Timber.w(error, "Could not undo an External control decision")
                    tableSaveFailed.value = true
                }
            }
        }
    }

    fun acceptRefusalOffer() = write(LISTENING) { manage.enableWithCurrentDevices() }

    fun dismissRefusalOffer() = write(LISTENING) { manage.dismissRefusalReoffer() }

    fun acceptNewDeviceOffer(device: SftpRendezvousDevice) = write(device.deviceId) {
        manage.acceptNewDeviceOffer(device.deviceId, device.deviceName)
    }

    fun dismissNewDeviceOffer(deviceId: String) = write(deviceId) {
        manage.dismissNewDeviceOffer(deviceId)
    }

    fun answer(key: Int, accepted: Boolean) {
        viewModelScope.launch { consent.answer(key, accepted) }
    }

    private fun write(row: String, change: suspend () -> Unit) {
        viewModelScope.launch {
            writes.withLock {
                failedRows.update { it - row }
                try {
                    change()
                } catch (error: IOException) {
                    Timber.w(error, "Could not save an External control decision")
                    failedRows.update { it + row }
                }
            }
        }
    }

    private suspend fun removeInvalidGrants(value: ExternalControlState) {
        val snapshot = value.directory
        if (!value.listening) return
        val listedIds = snapshot.devices.mapTo(HashSet()) { it.deviceId }
        value.grants.forEach { grant ->
            if (grant.deviceId in snapshot.changedKeys || (snapshot.complete && grant.deviceId !in listedIds)) {
                revokeInvalidGrant(grant.deviceId)
            }
        }
    }

    private suspend fun revokeInvalidGrant(deviceId: String) {
        try {
            writes.withLock { manage.revoke(deviceId) }
        } catch (error: IOException) {
            Timber.w(error, "Could not remove an invalid External control grant")
        }
    }

    private data class OfferInputs(
        val hasRefusal: Boolean,
        val refusalDismissed: Boolean,
        val optedIn: Boolean,
        val offeredIds: Set<String>,
    )

    companion object {
        const val LISTENING = "listening"
    }
}
