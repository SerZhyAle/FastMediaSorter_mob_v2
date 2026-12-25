package com.sza.fastmediasorter.ui.keybinding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.util.XrDeviceProbe
import com.sza.fastmediasorter.core.xr.VrMediaSectionContract
import com.sza.fastmediasorter.data.input.InputBindingRepository
import com.sza.fastmediasorter.data.local.preferences.CollapsibleSectionStore
import com.sza.fastmediasorter.data.local.preferences.SharedPreferencesCollapsibleSectionStore
import com.sza.fastmediasorter.domain.input.BindingSource
import com.sza.fastmediasorter.domain.input.CommandGroup
import com.sza.fastmediasorter.domain.input.InputBinding
import com.sza.fastmediasorter.domain.input.InputTrigger
import com.sza.fastmediasorter.domain.input.usecase.DetectConflictsUseCase
import com.sza.fastmediasorter.domain.input.usecase.ResetAllUseCase
import com.sza.fastmediasorter.domain.input.usecase.ResetBindingUseCase
import com.sza.fastmediasorter.domain.input.usecase.ResetGroupUseCase
import com.sza.fastmediasorter.domain.input.usecase.SetBindingUseCase
import com.sza.fastmediasorter.ui.keybinding.helpers.KeybindingRowLabelFormatter
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

sealed class PendingConfirmation {
    data class GroupReset(val group: CommandGroup) : PendingConfirmation()
    object AllReset : PendingConfirmation()
}

data class RemapUiState(
    val rows: List<KeybindingRow> = emptyList(),
    val filter: String = "",
    // S0535: default collapsed; init restores the persisted set from the consolidated store.
    val expandedGroups: Set<CommandGroup> = emptySet(),
    val pendingCapture: CaptureRequest? = null,
    val pendingConfirmation: PendingConfirmation? = null,
    // Every resolved binding of this build, not only the already conflicting ones: a capture collides
    // with a trigger that so far has a single owner.
    val bindings: List<InputBinding> = emptyList(),
    // Computed over the unfiltered rows: a search must not dim the reset of a changed section.
    val overriddenGroups: Set<CommandGroup> = emptySet()
)

data class KeybindingRow(
    val commandId: String,
    val group: CommandGroup,
    val labelKey: String, // pre-resolved localised label
    val bindings: Map<String, List<InputTrigger>>, // device → triggers
    val hasOverride: Boolean,
    val conflictWith: List<String> = emptyList()
)

data class CaptureRequest(val commandId: String, val device: String, val slot: Int)

@HiltViewModel
class KeybindingRemapViewModel @Inject constructor(
    @ApplicationContext appContext: Context,
    private val repo: InputBindingRepository,
    private val setBinding: SetBindingUseCase,
    private val resetBinding: ResetBindingUseCase,
    private val resetGroup: ResetGroupUseCase,
    private val resetAll: ResetAllUseCase,
    private val detectConflicts: DetectConflictsUseCase,
    private val formatter: KeybindingRowLabelFormatter,
    // S1134: same flavor-isolated gate MediaSettingsFragment uses - false on phone flavors
    // (standard/lite/photos/legacy), true on vr/noLegal - so the VR_ONLY group is hidden where no VR
    // runtime exists. Injecting the interface keeps this file free of BuildConfig flavor guards (Rule 14).
    private val vrMediaSection: VrMediaSectionContract,
) : ViewModel() {

    // A VR-capable build still runs on ordinary phones, where no VR event can ever arrive.
    private val isVrUsable = vrMediaSection.isAvailable && XrDeviceProbe.isXrDevice(appContext)

    // S0535: command groups are a stable set, so expansion persists between sessions (research 02 D3).
    private val sectionStore: CollapsibleSectionStore = SharedPreferencesCollapsibleSectionStore(appContext)

    private val allRows = MutableStateFlow<List<KeybindingRow>>(emptyList())
    private val _state = MutableStateFlow(RemapUiState(expandedGroups = restoreExpandedGroups()))
    val state: StateFlow<RemapUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            repo.observeResolvedBindings().collect { bindings ->
                val visibleBindings = filterForBuild(bindings)
                val rows = buildRows(visibleBindings, detectConflicts(visibleBindings))
                allRows.value = rows
                val overridden = rows.filter { it.hasOverride }.mapTo(mutableSetOf()) { it.group }
                _state.update { it.copy(bindings = visibleBindings, overriddenGroups = overridden) }
                refreshState()
            }
        }
    }

    fun onFilterChanged(query: String) {
        _state.update { it.copy(filter = query) }
        refreshState()
    }

    fun onGroupToggle(group: CommandGroup) {
        val current = _state.value.expandedGroups.toMutableSet()
        val nowExpanded = group !in current
        if (nowExpanded) current.add(group) else current.remove(group)
        _state.update { it.copy(expandedGroups = current) }
        sectionStore.setExpanded(keyFor(group), nowExpanded)
    }

    fun onRemapRequested(commandId: String, device: String, slot: Int) {
        _state.update { it.copy(pendingCapture = CaptureRequest(commandId, device, slot)) }
    }

    /** Commands that already own [trigger] and block it for the pending capture. */
    fun commandsAlreadyUsing(trigger: InputTrigger): List<String> {
        val current = _state.value
        val commandId = current.pendingCapture?.commandId ?: return emptyList()
        return detectConflicts.ownersOf(current.bindings, commandId, trigger)
    }

    fun onCaptureCompleted(trigger: InputTrigger) {
        val capture = _state.value.pendingCapture ?: return
        Timber.d(
            "Capture completed: commandId=%s device=%s trigger=%s",
            capture.commandId,
            capture.device,
            trigger.serialize()
        )
        viewModelScope.launch {
            setBinding(capture.commandId, capture.device, capture.slot, trigger)
            _state.update { it.copy(pendingCapture = null) }
        }
    }

    fun onCaptureCancelled() {
        _state.update { it.copy(pendingCapture = null) }
    }

    fun onResetRowRequested(commandId: String) {
        viewModelScope.launch {
            resetBinding(commandId)
        }
    }

    fun onResetGroupRequested(group: CommandGroup) {
        _state.update { it.copy(pendingConfirmation = PendingConfirmation.GroupReset(group)) }
    }

    fun onResetAllRequested() {
        _state.update { it.copy(pendingConfirmation = PendingConfirmation.AllReset) }
    }

    fun onConfirmReset(pending: PendingConfirmation) {
        _state.update { it.copy(pendingConfirmation = null) }
        viewModelScope.launch {
            when (pending) {
                is PendingConfirmation.GroupReset -> resetGroup(pending.group)
                PendingConfirmation.AllReset -> resetAll()
            }
        }
    }

    fun onCancelReset() {
        _state.update { it.copy(pendingConfirmation = null) }
    }

    // ----- private helpers -----

    private fun keyFor(group: CommandGroup): String = "keybinding__" + group.name.lowercase()

    private fun restoreExpandedGroups(): Set<CommandGroup> =
        CommandGroup.values().filterTo(mutableSetOf()) { sectionStore.isExpanded(keyFor(it), false) }

    private fun refreshState() {
        val filtered = applyFilter(allRows.value, _state.value.filter)
        _state.update { it.copy(rows = filtered) }
    }

    private fun applyFilter(rows: List<KeybindingRow>, query: String): List<KeybindingRow> {
        if (query.isBlank()) return rows
        val q = query.lowercase()
        return rows.filter { row ->
            row.labelKey.lowercase().contains(q) ||
                row.bindings.values.flatten().any { trigger ->
                    formatter.format(trigger).lowercase().contains(q)
                }
        }
    }

    // Drop VR triggers where VR is unusable (no runtime in the build, or not a headset) so
    // cross-device commands (e.g. Pause / Play) do not offer a dead VR remap slot.
    private fun filterForBuild(bindings: List<InputBinding>): List<InputBinding> =
        if (isVrUsable) {
            bindings
        } else {
            bindings.filterNot { it.trigger is InputTrigger.VrEvent }
        }

    private fun buildRows(bindings: List<InputBinding>, conflictMap: Map<InputTrigger, List<String>>): List<KeybindingRow> {
        val byCommand = bindings.groupBy { it.commandId }
        return byCommand.map { (commandId, list) ->
            val device2triggers = list
                .groupBy { deviceOf(it.trigger) }
                .mapValues { (_, items) -> items.map { it.trigger } }
            val myTriggers = list.map { it.trigger }
            val conflictingCommands = conflictMap.entries
                .filter { (trigger, _) -> trigger in myTriggers }
                .flatMap { (_, commands) -> commands.filter { it != commandId } }
                .distinct()
            KeybindingRow(
                commandId = commandId,
                group = CommandGroup.of(commandId),
                labelKey = formatter.resolveCommandLabel(commandId),
                bindings = device2triggers,
                hasOverride = list.any { it.source == BindingSource.OVERRIDE },
                conflictWith = conflictingCommands
            )
        }
            // S1134: drop the VR_ONLY section where VR is unusable; its bindings are never
            // dispatched there, so the rows are pure confusion (owner decision, spec-quiz 2026-07-20).
            .filter { isVrUsable || it.group != CommandGroup.VR_ONLY }
            .sortedWith(compareBy({ it.group.ordinal }, { it.commandId }))
    }

    private fun deviceOf(trigger: InputTrigger): String = when (trigger) {
        is InputTrigger.Key -> "keyboard"
        is InputTrigger.MouseButton -> "mouse"
        is InputTrigger.GamepadButton, is InputTrigger.GamepadAxis -> "gamepad"
        is InputTrigger.VrEvent -> "vr"
    }
}
