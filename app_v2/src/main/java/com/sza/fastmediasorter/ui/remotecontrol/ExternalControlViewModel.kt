package com.sza.fastmediasorter.ui.remotecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.notification.RemoteCommandConsentNotifier
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRecord
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRepository
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerCandidate
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteGrantChangePlan
import com.sza.fastmediasorter.domain.remotecontrol.RemoteTrustedController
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

internal sealed interface ExternalControlPickerTarget {
    data object AllDevices : ExternalControlPickerTarget
    data object NewDevices : ExternalControlPickerTarget
    data class Device(val key: RemoteControllerKey) : ExternalControlPickerTarget
}

internal data class ExternalControlUndoState(
    val changedCount: Int,
    val snapshots: Map<RemoteControllerKey, RemoteControllerGrant?>,
    val templateSnapshots: Map<RemoteTransport, Map<String, RemoteAccessLevel>> = emptyMap(),
)

internal data class ExternalControlState(
    val listening: Boolean = false,
    val directory: ExternalControlDirectory = ExternalControlDirectory(),
    val grants: List<RemoteControllerGrant> = emptyList(),
    val failedRows: Set<String> = emptySet(),
    val commands: List<RemoteVerbSpec> = emptyList(),
    val showRefusalOffer: Boolean = false,
    val newDeviceOffer: RemoteControlController? = null,
    val newDeviceTemplates: Map<RemoteTransport, Map<String, RemoteAccessLevel>> = emptyMap(),
    val pickerTarget: ExternalControlPickerTarget = ExternalControlPickerTarget.AllDevices,
    val undoState: ExternalControlUndoState? = null,
    val tableSaveFailed: Boolean = false,
    val personalMode: Boolean = false,
) {
    val selectedControllerKey: RemoteControllerKey?
        get() = (pickerTarget as? ExternalControlPickerTarget.Device)?.key
}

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
    private val pickerTarget = MutableStateFlow<ExternalControlPickerTarget>(ExternalControlPickerTarget.AllDevices)
    private val undoState = MutableStateFlow<ExternalControlUndoState?>(null)
    private val tableSaveFailed = MutableStateFlow(false)
    private val personalMode = MutableStateFlow(false)
    private var pickerInitialized = false

    init {
        refreshPersonalMode()
    }

    private val tableUiState = combine(
        manage.newDeviceTemplates,
        pickerTarget,
        undoState,
        tableSaveFailed,
        ::TableUiState,
    )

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
        tableUiState,
        personalMode,
    ) { core, offers, tableUi, isPersonal ->
        val showRefusalOffer = !isPersonal && !core.listening && !offers.refusalDismissed && offers.hasRefusal
        val grantsByKey = core.grants.associateBy(RemoteControllerGrant::key)
        val newDeviceOffer = if (!isPersonal && core.listening && offers.optedIn) {
            core.directory.controllers.firstOrNull { controller ->
                val allowed = grantsByKey[controller.key]?.isAllowed(core.commands) == true
                val templateActive = RemoteCommandGrantTable.resolveTemplateForNewDevice(
                    tableUi.templates[controller.transport].orEmpty(),
                    core.commands,
                ).isNotEmpty()
                !allowed && !templateActive && controller.key.offerToken() !in offers.offeredIds
            }
        } else {
            null
        }
        val effectivePicker = resolvePickerTarget(core, grantsByKey, tableUi.picker)
        core.copy(
            showRefusalOffer = showRefusalOffer,
            newDeviceOffer = newDeviceOffer,
            newDeviceTemplates = tableUi.templates,
            pickerTarget = effectivePicker,
            undoState = tableUi.undo,
            tableSaveFailed = tableUi.saveFailed,
            personalMode = isPersonal,
        )
    }
        .onEach(::removeInvalidGrants)
        .onEach(::reconcileVisibleDirectory)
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

    private fun resolvePickerTarget(
        core: ExternalControlState,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        current: ExternalControlPickerTarget,
    ): ExternalControlPickerTarget {
        val controllers = core.directory.controllers
        if (!core.listening || controllers.isEmpty()) return current
        val listedKeys = controllers.map(RemoteControlController::key)
        return when {
            !pickerInitialized -> {
                pickerInitialized = true
                initialPickerTarget(listedKeys, grantsByKey, core.commands)
                    .also { pickerTarget.value = it }
            }
            current is ExternalControlPickerTarget.Device && current.key !in listedKeys -> {
                initialPickerTarget(listedKeys, grantsByKey, core.commands)
                    .also { pickerTarget.value = it }
            }
            else -> current
        }
    }

    private fun initialPickerTarget(
        orderedKeys: List<RemoteControllerKey>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        allSpecs: List<RemoteVerbSpec>,
    ): ExternalControlPickerTarget = RemoteCommandGrantTable.initialPickerKey(orderedKeys, grantsByKey, allSpecs)
        ?.let(ExternalControlPickerTarget::Device)
        ?: ExternalControlPickerTarget.AllDevices

    fun refreshCommands() {
        availableCommands.value = currentAvailableCommands()
    }

    fun refreshPersonalMode() {
        viewModelScope.launch {
            try {
                personalMode.value = manage.isPersonalMode()
            } catch (error: IOException) {
                Timber.w(error, "Could not read access mode for External control")
            }
        }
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

    fun selectPickerTarget(target: ExternalControlPickerTarget) {
        pickerInitialized = true
        pickerTarget.value = target
    }

    fun selectController(key: RemoteControllerKey?) {
        selectPickerTarget(key?.let(ExternalControlPickerTarget::Device) ?: ExternalControlPickerTarget.AllDevices)
    }

    fun applyGrantPlan(plan: RemoteGrantChangePlan) {
        if (!plan.hasChanges) return
        viewModelScope.launch {
            writes.withLock {
                tableSaveFailed.value = false
                try {
                    if (plan.templateUpdates.isEmpty()) {
                        manage.applyCommandLevels(plan.updates)
                    } else {
                        manage.applyGrantChanges(plan.updates, plan.templateUpdates)
                    }
                    undoState.value = if (plan.undoable && plan.changedCellCount > 0) {
                        ExternalControlUndoState(
                            changedCount = plan.changedCellCount,
                            snapshots = plan.beforeSnapshots,
                            templateSnapshots = plan.beforeTemplates,
                        )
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
                    if (currentUndo.templateSnapshots.isEmpty()) {
                        manage.restoreGrants(currentUndo.snapshots)
                    } else {
                        manage.restoreGrantSnapshots(currentUndo.snapshots, currentUndo.templateSnapshots)
                    }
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
        // Preserve strict grants_v3 and new-devices untouched while in personal mode (REMOTE-CONTROL 0.29 rule 35).
        if (value.personalMode || !value.listening) return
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

    private suspend fun reconcileVisibleDirectory(value: ExternalControlState) {
        if (value.personalMode) return
        val snapshot = value.directory
        if (snapshot.checked) {
            reconcileCarrier(
                transport = RemoteTransport.SERVER,
                controllers = snapshot.controllers,
                changedKeys = snapshot.changedKeys,
                complete = snapshot.complete,
            )
        }
        if (snapshot.driveChecked) {
            reconcileCarrier(
                transport = RemoteTransport.VIA_GD,
                controllers = snapshot.controllers,
                changedKeys = snapshot.driveChangedKeys,
                complete = snapshot.driveComplete,
            )
        }
    }

    private suspend fun reconcileCarrier(
        transport: RemoteTransport,
        controllers: List<RemoteControlController>,
        changedKeys: Set<String>,
        complete: Boolean,
    ) {
        val trusted = controllers.mapNotNull { controller ->
            if (controller.transport != transport) return@mapNotNull null
            val kem = controller.device.e2eKem?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            RemoteTrustedController(controller.device.deviceId, controller.device.deviceName, kem, transport)
        }
        try {
            writes.withLock {
                manage.reconcileControllers(transport, trusted, changedKeys, complete)
            }
        } catch (error: IOException) {
            Timber.w(error, "Could not reconcile %s remote-control controllers", transport.wire)
        }
    }

    private data class TableUiState(
        val templates: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        val picker: ExternalControlPickerTarget,
        val undo: ExternalControlUndoState?,
        val saveFailed: Boolean,
    )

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
