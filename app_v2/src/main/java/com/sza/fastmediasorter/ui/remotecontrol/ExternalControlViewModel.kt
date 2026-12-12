package com.sza.fastmediasorter.ui.remotecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.notification.RemoteCommandConsentNotifier
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConsentMode
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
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

internal data class ExternalControlState(
    val listening: Boolean = false,
    val directory: ExternalControlDirectory = ExternalControlDirectory(),
    val grants: List<RemoteControllerGrant> = emptyList(),
    val failedRows: Set<String> = emptySet(),
    val commands: List<RemoteVerbSpec> = emptyList(),
    val showRefusalOffer: Boolean = false,
    val newDeviceOffer: SftpRendezvousDevice? = null,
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
    val state = combine(coreState, offerInputs) { core, offers ->
        val showRefusalOffer = !core.listening && !offers.refusalDismissed && offers.hasRefusal
        val grantedIds = core.grants.mapTo(HashSet()) { it.deviceId }
        val newDeviceOffer = if (core.listening && offers.optedIn) {
            core.directory.devices.firstOrNull { it.deviceId !in grantedIds && it.deviceId !in offers.offeredIds }
        } else {
            null
        }
        core.copy(showRefusalOffer = showRefusalOffer, newDeviceOffer = newDeviceOffer)
    }
        .onEach(::removeInvalidGrants)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), ExternalControlState())

    val request = consent.prompt
    val log = manage.recentLog

    fun refreshCommands() {
        availableCommands.value = currentAvailableCommands()
    }

    private fun currentAvailableCommands(): List<RemoteVerbSpec> =
        handlers.filter { it.available() }.map(RemoteVerbHandler::spec).sortedBy { it.name }

    fun setListening(on: Boolean) = write(LISTENING) { manage.setListening(on) }

    fun setGranted(deviceId: String, granted: Boolean) = write(deviceId) {
        val device = state.value.directory.devices.firstOrNull { it.deviceId == deviceId }
        if (granted && device != null && state.value.listening) {
            manage.grant(deviceId, device.deviceName)
        } else if (!granted) {
            manage.revoke(deviceId)
        }
    }

    /** Default class modes only, as the per-device checkbox grants; no risky class becomes "Always allow". */
    fun grantAll() = write(LISTENING) {
        val value = state.value
        if (!value.listening) return@write
        val granted = value.grants.mapTo(HashSet()) { it.deviceId }
        value.directory.devices
            .filter { it.deviceId !in granted }
            .forEach { manage.grant(it.deviceId, it.deviceName) }
    }

    fun setClass(deviceId: String, risk: RemoteRiskClass, mode: RemoteConsentMode?) = write(deviceId) {
        if (state.value.listening && state.value.directory.devices.any { it.deviceId == deviceId }) {
            if (mode == null) manage.denyClass(deviceId, risk) else manage.setMode(deviceId, risk, mode)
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
