package com.sza.fastmediasorter.ui.scheduledops

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.notification.RemoteScheduleConsentNotifier
import com.sza.fastmediasorter.core.notification.RemoteScheduleConsentPrompt
import com.sza.fastmediasorter.data.repository.settings.RemoteScheduleConsentPolicy
import com.sza.fastmediasorter.data.repository.settings.RemoteScheduleConsentStore
import com.sza.fastmediasorter.domain.exchange.AccountDirectoryShareManager
import com.sza.fastmediasorter.domain.exchange.RemoteScheduleSendManager
import com.sza.fastmediasorter.domain.exchange.SharedAccountDirectory
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeDiagnosis
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleDefinition
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleDiagnosisMapper
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleHistoryResult
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleOperation
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleOutcome
import com.sza.fastmediasorter.domain.remoteschedule.RemoteSchedulePlace
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A remote device that accepts `schedule-v1` requests through [entry]. */
data class RemoteScheduleTarget(
    val entry: DeviceExchangeAccountEntry,
    val device: SftpRendezvousDevice,
    val sealState: ExchangeSealState,
) {
    val key: String get() = "${entry.identity}#${device.deviceId}"
}

/** Live directory state of remote schedule targets across exchange accounts. */
data class RemoteScheduleDirectoryState(
    val targets: List<RemoteScheduleTarget> = emptyList(),
    val checking: Boolean = false,
    val hasExchangeAccounts: Boolean = false,
    val hasScheduleCapableServer: Boolean = false,
)

/** UI state for the remote-device branch of [ScheduledOperationsActivity]. */
data class RemoteScheduleUiState(
    val selectedTarget: RemoteScheduleTarget? = null,
    val loading: Boolean = false,
    val operations: List<RemoteScheduleOperation> = emptyList(),
    val truncated: Boolean = false,
    val places: List<RemoteSchedulePlace> = emptyList(),
    val placesLoadedForDeviceId: String? = null,
    val placesLoading: Boolean = false,
    val placesFailure: ExchangeDiagnosis? = null,
    val failure: ExchangeDiagnosis? = null,
    val busy: Boolean = false,
)

/** One-shot UI feedback events for remote schedule mutations. */
sealed interface RemoteScheduleEvent {
    data class Saved(val deviceName: String) : RemoteScheduleEvent
    data class Deleted(val deviceName: String) : RemoteScheduleEvent
    data class RunResult(val deviceName: String, val started: Boolean) : RemoteScheduleEvent
    data class ActionFailed(val diagnosis: ExchangeDiagnosis) : RemoteScheduleEvent
}

/** Owns remote-device selection, places caching, CRUD, and live run polling for [ScheduledOperationsActivity]. */
@HiltViewModel
@Suppress("TooManyFunctions")
class RemoteScheduledOperationsViewModel @Inject constructor(
    private val accounts: ManageExchangeAccountsUseCase,
    shared: AccountDirectoryShareManager,
    private val sender: RemoteScheduleSendManager,
    private val consentStore: RemoteScheduleConsentStore,
    private val consentNotifier: RemoteScheduleConsentNotifier,
) : ViewModel() {

    val consentPolicy: StateFlow<RemoteScheduleConsentPolicy> = consentStore.policy
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), RemoteScheduleConsentPolicy.ASK)

    val activeConsentPrompt: StateFlow<RemoteScheduleConsentPrompt?> = consentNotifier.prompt

    fun setConsentPolicy(policy: RemoteScheduleConsentPolicy) {
        viewModelScope.launch { consentStore.setPolicy(policy) }
    }

    fun answerConsentPrompt(key: Int, accepted: Boolean) {
        consentNotifier.answer(key, accepted)
    }

    private val mutableUiState = MutableStateFlow(RemoteScheduleUiState())
    val uiState: StateFlow<RemoteScheduleUiState> = mutableUiState.asStateFlow()

    private val mutableEvents = MutableSharedFlow<RemoteScheduleEvent>(extraBufferCapacity = EVENT_BUFFER)
    val events: SharedFlow<RemoteScheduleEvent> = mutableEvents.asSharedFlow()

    private val postRunPollDeadlineMs = MutableStateFlow(0L)
    private var pendingTarget: Pair<String, String>? = null
    private var listJob: Job? = null
    private var placesJob: Job? = null

    val directoryState: StateFlow<RemoteScheduleDirectoryState> = combine(
        accounts.entries,
        shared.directories,
    ) { held, directories ->
        buildDirectoryState(held, directories)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), RemoteScheduleDirectoryState())

    /** True only while a remote target is selected and a run is active or just started (`F8-05`, ADR-3). */
    val shouldPollRunning: Flow<Boolean> = combine(uiState, postRunPollDeadlineMs) { state, deadline ->
        val hasTarget = state.selectedTarget != null
        val running = state.operations.any { it.state.running }
        val inGrace = SystemClock.elapsedRealtime() < deadline
        hasTarget && (running || inGrace)
    }.distinctUntilChanged()

    init {
        viewModelScope.launch {
            directoryState.collect { dir -> syncSelectedTarget(dir) }
        }
    }

    fun requestInitialTarget(entryIdentity: String, deviceId: String) {
        val target = directoryState.value.targets.firstOrNull {
            it.entry.identity == entryIdentity && it.device.deviceId == deviceId
        }
        if (target != null) {
            pendingTarget = null
            selectTarget(target)
        } else {
            pendingTarget = entryIdentity to deviceId
        }
    }

    fun selectLocal() {
        pendingTarget = null
        listJob?.cancel()
        placesJob?.cancel()
        postRunPollDeadlineMs.value = 0L
        mutableUiState.value = RemoteScheduleUiState()
    }

    fun selectTarget(target: RemoteScheduleTarget) {
        val previous = mutableUiState.value.selectedTarget
        val sameDevice = previous?.key == target.key
        mutableUiState.update { state ->
            state.copy(
                selectedTarget = target,
                failure = null,
                operations = if (sameDevice) state.operations else emptyList(),
                truncated = if (sameDevice) state.truncated else false,
                places = if (sameDevice) state.places else emptyList(),
                placesLoadedForDeviceId = if (sameDevice) state.placesLoadedForDeviceId else null,
                placesFailure = if (sameDevice) state.placesFailure else null,
            )
        }
        refreshList(silent = false)
    }

    fun refreshList(silent: Boolean = false) {
        val target = mutableUiState.value.selectedTarget ?: return
        val sealDiagnosis = sealFailureDiagnosis(target.sealState)
        if (sealDiagnosis != null) {
            mutableUiState.update { it.copy(loading = false, failure = sealDiagnosis) }
            return
        }
        listJob?.cancel()
        listJob = viewModelScope.launch {
            if (!silent) mutableUiState.update { it.copy(loading = true, failure = null) }
            when (val outcome = sender.fetchList(target.entry, target.device)) {
                is RemoteScheduleOutcome.Ok -> mutableUiState.update { state ->
                    state.copy(
                        loading = false,
                        operations = outcome.value.operations,
                        truncated = outcome.value.truncated,
                        failure = null,
                    )
                }
                else -> {
                    val diagnosis = RemoteScheduleDiagnosisMapper.toDiagnosis(outcome)
                    mutableUiState.update { state ->
                        state.copy(loading = false, failure = diagnosis)
                    }
                }
            }
        }
    }

    fun loadPlaces(force: Boolean = false) {
        val target = mutableUiState.value.selectedTarget ?: return
        val current = mutableUiState.value
        val alreadyLoaded = !force &&
            current.placesLoadedForDeviceId == target.device.deviceId &&
            current.placesFailure == null
        val sealDiagnosis = sealFailureDiagnosis(target.sealState)
        when {
            alreadyLoaded -> Unit
            sealDiagnosis != null ->
                mutableUiState.update { it.copy(placesLoading = false, placesFailure = sealDiagnosis) }
            else -> fetchPlaces(target)
        }
    }

    private fun fetchPlaces(target: RemoteScheduleTarget) {
        placesJob?.cancel()
        placesJob = viewModelScope.launch {
            mutableUiState.update { it.copy(placesLoading = true, placesFailure = null) }
            when (val outcome = sender.fetchPlaces(target.entry, target.device)) {
                is RemoteScheduleOutcome.Ok -> mutableUiState.update { state ->
                    state.copy(
                        placesLoading = false,
                        places = outcome.value.places,
                        placesLoadedForDeviceId = target.device.deviceId,
                        placesFailure = null,
                    )
                }
                else -> mutableUiState.update { state ->
                    state.copy(
                        placesLoading = false,
                        placesFailure = RemoteScheduleDiagnosisMapper.toDiagnosis(outcome),
                    )
                }
            }
        }
    }

    fun createOperationWithResult(
        definition: RemoteScheduleDefinition,
        onResult: (ExchangeDiagnosis?) -> Unit,
    ) {
        val target = mutableUiState.value.selectedTarget ?: return
        viewModelScope.launch {
            mutableUiState.update { it.copy(busy = true) }
            val outcome = sender.createOperation(target.entry, target.device, definition)
            handleSaveOutcome(target, outcome, onResult)
        }
    }

    fun updateOperationWithResult(
        operationId: String,
        original: RemoteScheduleDefinition,
        edited: RemoteScheduleDefinition,
        onResult: (ExchangeDiagnosis?) -> Unit,
    ) {
        val target = mutableUiState.value.selectedTarget ?: return
        viewModelScope.launch {
            mutableUiState.update { it.copy(busy = true) }
            val outcome = sender.updateOperation(target.entry, target.device, operationId, original, edited)
            handleSaveOutcome(target, outcome, onResult)
        }
    }

    fun toggleEnabled(operation: RemoteScheduleOperation) {
        val target = mutableUiState.value.selectedTarget ?: return
        viewModelScope.launch {
            mutableUiState.update { it.copy(busy = true) }
            val outcome = sender.toggleEnabled(
                target.entry,
                target.device,
                operation.operationId,
                !operation.definition.enabled,
            )
            handleSaveOutcome(target, outcome, onResult = null)
        }
    }

    fun deleteOperation(operationId: String) {
        val target = mutableUiState.value.selectedTarget ?: return
        viewModelScope.launch {
            mutableUiState.update { it.copy(busy = true) }
            when (val outcome = sender.deleteOperation(target.entry, target.device, operationId)) {
                is RemoteScheduleOutcome.Ok -> {
                    mutableUiState.update { state ->
                        state.copy(
                            busy = false,
                            operations = state.operations.filterNot { it.operationId == operationId },
                        )
                    }
                    mutableEvents.tryEmit(RemoteScheduleEvent.Deleted(target.device.deviceName))
                }
                else -> emitMutationFailure(outcome)
            }
        }
    }

    fun runNow(operationId: String) {
        val target = mutableUiState.value.selectedTarget ?: return
        viewModelScope.launch {
            mutableUiState.update { it.copy(busy = true) }
            when (val outcome = sender.runOperation(target.entry, target.device, operationId)) {
                is RemoteScheduleOutcome.Ok -> {
                    mutableUiState.update { it.copy(busy = false) }
                    if (outcome.value.started) {
                        postRunPollDeadlineMs.value = SystemClock.elapsedRealtime() + POST_RUN_POLL_GRACE_MS
                    }
                    mutableEvents.tryEmit(
                        RemoteScheduleEvent.RunResult(target.device.deviceName, outcome.value.started),
                    )
                    refreshList(silent = true)
                }
                else -> emitMutationFailure(outcome)
            }
        }
    }

    suspend fun loadHistory(operationId: String): RemoteScheduleOutcome<RemoteScheduleHistoryResult> {
        val target = mutableUiState.value.selectedTarget ?: return RemoteScheduleOutcome.NotSent
        val sealDiagnosis = sealFailureDiagnosis(target.sealState)
        return if (sealDiagnosis != null) {
            if (target.sealState == ExchangeSealState.KEY_CHANGED) {
                RemoteScheduleOutcome.KeyChanged
            } else {
                RemoteScheduleOutcome.E2eMissing
            }
        } else {
            sender.fetchHistory(target.entry, target.device, operationId)
        }
    }

    /** Polls `list` on a fixed cadence while collected in `STARTED` state and [shouldPollRunning] is true. */
    suspend fun runLivePollingLoop() {
        while (currentCoroutineContext().isActive) {
            delay(POLL_INTERVAL_MS)
            val target = mutableUiState.value.selectedTarget ?: break
            val outcome = sender.fetchList(target.entry, target.device)
            if (outcome is RemoteScheduleOutcome.Ok) {
                mutableUiState.update { state ->
                    if (state.selectedTarget?.key == target.key) {
                        state.copy(
                            operations = outcome.value.operations,
                            truncated = outcome.value.truncated,
                            failure = null,
                        )
                    } else {
                        state
                    }
                }
            }
        }
    }

    private fun handleSaveOutcome(
        target: RemoteScheduleTarget,
        outcome: RemoteScheduleOutcome<com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleSaveResult>,
        onResult: ((ExchangeDiagnosis?) -> Unit)?,
    ) {
        when (outcome) {
            is RemoteScheduleOutcome.Ok -> {
                val saved = outcome.value.operation
                mutableUiState.update { state ->
                    val existingIndex = state.operations.indexOfFirst { it.operationId == saved.operationId }
                    val nextList = if (existingIndex >= 0) {
                        state.operations.toMutableList().apply { set(existingIndex, saved) }
                    } else {
                        state.operations + saved
                    }
                    state.copy(busy = false, operations = nextList, failure = null)
                }
                mutableEvents.tryEmit(RemoteScheduleEvent.Saved(target.device.deviceName))
                onResult?.invoke(null)
            }
            else -> {
                val diagnosis = RemoteScheduleDiagnosisMapper.toDiagnosis(outcome)
                mutableUiState.update { it.copy(busy = false) }
                if (onResult != null) {
                    onResult(diagnosis)
                } else {
                    diagnosis?.let { mutableEvents.tryEmit(RemoteScheduleEvent.ActionFailed(it)) }
                }
            }
        }
    }

    private fun emitMutationFailure(outcome: RemoteScheduleOutcome<*>) {
        mutableUiState.update { it.copy(busy = false) }
        RemoteScheduleDiagnosisMapper.toDiagnosis(outcome)?.let {
            mutableEvents.tryEmit(RemoteScheduleEvent.ActionFailed(it))
        }
    }

    private suspend fun buildDirectoryState(
        held: List<DeviceExchangeAccountEntry>,
        directories: List<SharedAccountDirectory>,
    ): RemoteScheduleDirectoryState {
        val scheduleEntries = held.filter(DeviceExchangeAccountEntry::takesPartInSchedule)
        if (scheduleEntries.isEmpty()) {
            return RemoteScheduleDirectoryState(
                targets = emptyList(),
                checking = false,
                hasExchangeAccounts = held.isNotEmpty(),
                hasScheduleCapableServer = false,
            )
        }
        val scheduleIds = scheduleEntries.mapTo(HashSet(), DeviceExchangeAccountEntry::identity)
        val relevantParts = directories.filter { it.entry.identity in scheduleIds }
        val checking = relevantParts.isEmpty() || relevantParts.any { it is SharedAccountDirectory.Checking }
        val targets = relevantParts
            .filterIsInstance<SharedAccountDirectory.Listed>()
            .flatMap { listed -> extractTargets(listed.entry, listed.devices) }
            .distinctBy { it.key }
            .sortedWith(compareBy({ !it.device.isOnline }, { it.device.deviceName.lowercase() }))
        return RemoteScheduleDirectoryState(
            targets = targets,
            checking = checking,
            hasExchangeAccounts = held.isNotEmpty(),
            hasScheduleCapableServer = true,
        )
    }

    private suspend fun extractTargets(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
    ): List<RemoteScheduleTarget> {
        val sealStates = accounts.sealStates(entry, devices)
        return devices
            .filter { it.deviceId != entry.deviceId && it.supportsRemoteSchedule }
            .map { device ->
                RemoteScheduleTarget(
                    entry = entry,
                    device = device,
                    sealState = sealStates[device.deviceId] ?: ExchangeSealState.E2E_MISSING,
                )
            }
    }

    private fun syncSelectedTarget(dir: RemoteScheduleDirectoryState) {
        val pending = pendingTarget
        if (pending != null) {
            val match = dir.targets.firstOrNull {
                it.entry.identity == pending.first && it.device.deviceId == pending.second
            }
            if (match != null) {
                pendingTarget = null
                selectTarget(match)
                return
            }
        }
        val current = mutableUiState.value.selectedTarget ?: return
        val updated = dir.targets.firstOrNull { it.key == current.key }
        if (updated != null && updated != current) {
            mutableUiState.update { it.copy(selectedTarget = updated) }
        }
    }

    private fun sealFailureDiagnosis(sealState: ExchangeSealState): ExchangeDiagnosis? = when (sealState) {
        ExchangeSealState.TRUSTED -> null
        ExchangeSealState.E2E_MISSING -> ExchangeDiagnosis(ExchangeMessage.E2E_MISSING, emptyList())
        ExchangeSealState.KEY_CHANGED -> ExchangeDiagnosis(ExchangeMessage.KEY_CHANGED, emptyList())
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val POLL_INTERVAL_MS = 3_000L
        const val POST_RUN_POLL_GRACE_MS = 15_000L
        const val EVENT_BUFFER = 8
    }
}
