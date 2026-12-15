package com.sza.fastmediasorter.ui.tourist.customization

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.domain.model.sensors.SensorCapability
import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig
import com.sza.fastmediasorter.domain.model.tourist.TouristTileLayoutResolver
import com.sza.fastmediasorter.domain.model.tourist.TouristTilePreset
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import com.sza.fastmediasorter.domain.model.tourist.isOfferedFor
import com.sza.fastmediasorter.domain.repository.SensorAvailabilityRepository
import com.sza.fastmediasorter.domain.usecase.tourist.EditTouristTileConfigUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.EditTouristTileConfigUseCase.TileConfigEditResult
import com.sza.fastmediasorter.domain.usecase.tourist.ObserveTouristTileConfigUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * FMSAND-5668: row state for one offered tile inside [TouristTileCustomizationActivity].
 */
data class TouristTileConfigRow(
    val tile: TouristTileType,
    val visible: Boolean,
)

/**
 * FMSAND-5668: complete UI snapshot for the phone tile customization editor.
 */
data class TouristTileCustomizationUiState(
    val rows: List<TouristTileConfigRow> = emptyList(),
    val activePreset: TouristTilePreset? = TouristTilePreset.ALL_SENSORS,
    val showWatchSync: Boolean = false,
    val syncToWatch: Boolean = true,
    val isDefault: Boolean = true,
)

sealed interface TileCustomizationEvent {
    data object MinOneTileMessage : TileCustomizationEvent
}

/**
 * FMSAND-5668: manages tile visibility, drag/arrow ordering, built-in presets, and watch sync
 * preference for the Tourist dashboard editor.
 */
@HiltViewModel
class TouristTileCustomizationViewModel @Inject constructor(
    observeTileConfigUseCase: ObserveTouristTileConfigUseCase,
    private val editTileConfigUseCase: EditTouristTileConfigUseCase,
    sensorAvailabilityRepository: SensorAvailabilityRepository,
    capabilityAvailability: CapabilityAvailability,
) : ViewModel() {

    private val offeredTiles: List<TouristTileType> = buildOfferedTiles(
        sensorAvailabilityRepository,
        capabilityAvailability,
    )

    private val eventChannel = Channel<TileCustomizationEvent>(Channel.BUFFERED)
    val events: Flow<TileCustomizationEvent> = eventChannel.receiveAsFlow()

    val uiState: StateFlow<TouristTileCustomizationUiState> = observeTileConfigUseCase()
        .map { config -> toUiState(config) }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = toUiState(TouristTileConfig()),
        )

    fun toggleVisibility(tile: TouristTileType, visible: Boolean) {
        viewModelScope.launch {
            val result = editTileConfigUseCase.toggleVisibility(tile, visible, offeredTiles)
            if (result == TileConfigEditResult.LastVisibleTileBlocked) {
                eventChannel.send(TileCustomizationEvent.MinOneTileMessage)
            }
        }
    }

    fun moveTile(tile: TouristTileType, direction: Int) {
        val currentOrder = uiState.value.rows.map { it.tile }
        val index = currentOrder.indexOf(tile)
        val targetIndex = index + direction
        if (index < 0 || targetIndex !in currentOrder.indices) return
        val mutable = currentOrder.toMutableList()
        val moved = mutable.removeAt(index)
        mutable.add(targetIndex, moved)
        commitOrder(mutable)
    }

    fun commitOrder(newOrder: List<TouristTileType>) {
        if (newOrder.isEmpty()) return
        viewModelScope.launch {
            editTileConfigUseCase.reorderOffered(newOrder)
        }
    }

    fun applyPreset(preset: TouristTilePreset) {
        viewModelScope.launch {
            editTileConfigUseCase.applyPreset(preset)
        }
    }

    fun resetToDefault() {
        viewModelScope.launch {
            editTileConfigUseCase.resetToDefault()
        }
    }

    fun setSyncToWatch(enabled: Boolean) {
        viewModelScope.launch {
            editTileConfigUseCase.setSyncToWatch(enabled)
        }
    }

    private fun toUiState(config: TouristTileConfig): TouristTileCustomizationUiState {
        val ordered = TouristTileLayoutResolver.orderedAllOffered(config, offeredTiles)
        val visibleSet = TouristTileLayoutResolver.visibleOffered(config, offeredTiles).toSet()
        val rows = ordered.map { tile -> TouristTileConfigRow(tile = tile, visible = tile in visibleSet) }
        val activePreset = TouristTileLayoutResolver.activePresetOrNull(config, offeredTiles)
        return TouristTileCustomizationUiState(
            rows = rows,
            activePreset = activePreset,
            showWatchSync = editTileConfigUseCase.isWatchSyncSupported,
            syncToWatch = config.syncToWatch,
            isDefault = activePreset == TouristTilePreset.ALL_SENSORS && ordered == offeredTiles,
        )
    }

    private fun buildOfferedTiles(
        sensorAvailabilityRepository: SensorAvailabilityRepository,
        capabilityAvailability: CapabilityAvailability,
    ): List<TouristTileType> {
        val capabilities = SensorCapability.entries
            .filter { sensorAvailabilityRepository.isAvailable(it) }
            .toSet()
        val watchOffered = capabilityAvailability.isWatchHealthAvailable()
        return TouristTileType.entries.filter { it.isOfferedFor(capabilities, watchOffered) }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
