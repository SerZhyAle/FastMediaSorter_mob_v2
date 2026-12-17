package com.sza.fastmediasorter.ui.remotecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.notification.RemoteCommandConsentNotifier
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRecord
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRepository
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerCandidate
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteGrantChangePlan
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectory
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectoryManager
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteControlController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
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
    val snapshots: Map<RemoteControllerKey, RemoteControllerGrant?>,
)

internal data class ExternalControlState(
    val listening: Boolean = false,
    val directory: ExternalControlDirectory = ExternalControlDirectory(),
    val grants: List<RemoteControllerGrant> = emptyList(),
    val failedRows: Set<String> = emptySet(),
    val commands: List<RemoteVerbSpec> = emptyList(),
    val showRefusalOffer: Boolean = false,
    val newDeviceOffer: RemoteControlController? = null,
    val selectedControllerKey: RemoteControllerKey? = null,
    val undoState: ExternalControlUndoState? = null,
    val tableSaveFailed: Boolean = false,
)

@HiltViewModel
internal class ExternalControlViewModel @Inject constructor(
    private val manage: ManageRemoteControlUseCase,
    directoryManager: ExternalControlDirectoryManager,
    private val consent: RemoteCommandConsentNotifier,
    private val handlers: Set<@JvmSuppressWildcards RemoteVerbHandler>,
    private val questions: DeviceQuestionRepository,
) : ViewModel() {
    private val writes = Mutex()
    private val failedRows = MutableStateFlow<Set<String>>(emptySet())
    private val availableCommands = MutableStateFlow(currentAvailableCommands())
    private val selectedControllerKey = MutableStateFlow<RemoteControllerKey?>(null)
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
        selectedControllerKey,
        undoState,
        tableSaveFailed,
    ) { core, offers, pickedKey, undo, saveFailed ->
        val showRefusalOffer = !core.listening && !offers.refusalDismissed && offers.hasRefusal
        val grantsByKey = core.grants.associateBy(RemoteControllerGrant::key)
        val newDeviceOffer = if (core.listening && offers.optedIn) {
            core.directory.controllers.firstOrNull { controller ->
                val allowed = grantsByKey[controller.key]?.isAllowed(core.commands) == true
                !allowed && controller.key.offerToken() !in offers.offeredIds
            }
        } else {
            null
        }
        val effectivePickerKey = resolvePickerControllerKey(core, grantsByKey, pickedKey)
        core.copy(
            showRefusalOffer = showRefusalOffer,
            newDeviceOffer = newDeviceOffer,
            selectedControllerKey = effectivePickerKey,
            undoState = undo,
            tableSaveFailed = saveFailed,
        )
    }
        .onEach(::removeInvalidGrants)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), ExternalControlState())

    val request = consent.prompt
    val log = manage.recentLog
    val lastView = manage.lastView
    val askLockScreen: StateFlow<Boolean> =
        questions.allowLockScreen.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), false)
    val askHistory: Flow<List<DeviceQuestionRecord>> = questions.history

    fun setAskLockScreen(allowed: Boolean) = write(ASK_LOCK_SCREEN) { questions.setAllowLockScreen(allowed) }

    fun setLastView(view: String) {
        viewModelScope.launch {
            try {
                manage.setLastView(view)
            } catch (error: IOException) {
                Timber.w(error, "Could not save External control view")
            }
        }
    }

    private fun resolvePickerControllerKey(
        core: ExternalControlState,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        pickedKey: RemoteControllerKey?,
    ): RemoteControllerKey? {
        val controllers = core.directory.controllers
        if (!core.listening || controllers.isEmpty()) return pickedKey
        val listedKeys = controllers.map(RemoteControlController::key)
        val nextKey = when {
            !pickerInitialized -> {
                pickerInitialized = true
                RemoteCommandGrantTable.initialPickerKey(listedKeys, grantsByKey, core.commands)
                    .also { selectedControllerKey.value = it }
            }
            pickedKey != null && pickedKey !in listedKeys -> {
                RemoteCommandGrantTable.initialPickerKey(listedKeys, grantsByKey, core.commands)
                    .also { selectedControllerKey.value = it }
            }
            else -> pickedKey
        }
        return nextKey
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

    fun selectController(key: RemoteControllerKey?) {
        pickerInitialized = true
        selectedControllerKey.value = key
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

    fun acceptRefusalOffer() = write(LISTENING) {
        val driveExtras = state.value.directory.controllers
            .filter { it.transport == RemoteTransport.VIA_GD }
            .map { RemoteControllerCandidate(it.device.deviceId, it.device.deviceName, it.transport) }
        manage.enableWithCurrentDevices(driveExtras)
    }

    fun dismissRefusalOffer() = write(LISTENING) { manage.dismissRefusalReoffer() }

    fun acceptNewDeviceOffer(controller: RemoteControlController) = write(controller.key.offerToken()) {
        manage.acceptNewDeviceOffer(controller.key, controller.device.deviceName)
    }

    fun dismissNewDeviceOffer(key: RemoteControllerKey) = write(key.offerToken()) {
        manage.dismissNewDeviceOffer(key)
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
        val serverListed = snapshot.controllers
            .filter { it.transport == RemoteTransport.SERVER }
            .mapTo(HashSet()) { it.device.deviceId }
        val driveListed = snapshot.controllers
            .filter { it.transport == RemoteTransport.VIA_GD }
            .mapTo(HashSet()) { it.device.deviceId }
        value.grants.forEach { grant ->
            val invalid = when (grant.transport) {
                RemoteTransport.SERVER ->
                    grant.deviceId in snapshot.changedKeys || (snapshot.complete && grant.deviceId !in serverListed)
                RemoteTransport.VIA_GD ->
                    grant.deviceId in snapshot.driveChangedKeys ||
                        (snapshot.driveComplete && grant.deviceId !in driveListed)
            }
            if (invalid) {
                revokeInvalidGrant(grant.deviceId, grant.transport)
            }
        }
    }

    private suspend fun revokeInvalidGrant(deviceId: String, transport: RemoteTransport) {
        try {
            writes.withLock {
                // The picker's own write re-emits the state before the grants flow catches up,
                // so a grant an earlier pass removed can be judged twice.
                val key = RemoteControllerKey(deviceId, transport)
                if (manage.grants.first().any { it.key == key }) manage.revoke(deviceId, transport)
            }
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
        const val ASK_LOCK_SCREEN = "ask-lock-screen"
    }
}
