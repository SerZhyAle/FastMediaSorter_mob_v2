package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig
import com.sza.fastmediasorter.domain.model.tourist.TouristTileLayoutResolver
import com.sza.fastmediasorter.domain.model.tourist.TouristTilePreset
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import com.sza.fastmediasorter.domain.repository.TouristTileConfigRepository
import com.sza.fastmediasorter.domain.repository.TouristTileSyncPublisher
import javax.inject.Inject

/**
 * FMSAND-5668: mutates phone Tourist tile visibility, ordering, presets, and watch sync preference,
 * enforcing the "at least one visible tile" invariant and syncing changes to the paired watch.
 */
class EditTouristTileConfigUseCase @Inject constructor(
    private val repository: TouristTileConfigRepository,
    private val syncPublisher: TouristTileSyncPublisher,
) {

    sealed interface TileConfigEditResult {
        data object Applied : TileConfigEditResult
        data object LastVisibleTileBlocked : TileConfigEditResult
    }

    val isWatchSyncSupported: Boolean
        get() = syncPublisher.isSupported

    suspend fun toggleVisibility(
        tile: TouristTileType,
        visible: Boolean,
        offered: List<TouristTileType>,
    ): TileConfigEditResult {
        repository.ensureLoaded()
        val current = repository.config.value
        val currentVisible = TouristTileLayoutResolver.visibleOffered(current, offered)
        if (!visible && currentVisible.size <= 1 && tile in currentVisible) {
            return TileConfigEditResult.LastVisibleTileBlocked
        }
        val updated = repository.update { state ->
            val nextHidden = if (visible) {
                state.hiddenNames - tile.name
            } else {
                state.hiddenNames + tile.name
            }
            val nextOrdered = state.orderedNames.ifEmpty {
                TouristTileLayoutResolver.orderedAllOffered(state, offered).map { it.name }
            }
            state.copy(
                orderedNames = nextOrdered,
                hiddenNames = nextHidden,
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
        publishIfEnabled(updated)
        return TileConfigEditResult.Applied
    }

    suspend fun reorderOffered(newOfferedOrder: List<TouristTileType>) {
        val offeredNames = newOfferedOrder.map { it.name }
        val offeredNameSet = offeredNames.toSet()
        val updated = repository.update { state ->
            val currentAll = state.orderedNames.ifEmpty { TouristTileType.entries.map { it.name } }
            val trailing = currentAll.filter { it !in offeredNameSet }
            val missing = TouristTileType.entries.map { it.name }.filter { it !in offeredNameSet && it !in trailing }
            state.copy(
                orderedNames = offeredNames + trailing + missing,
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
        publishIfEnabled(updated)
    }

    suspend fun applyPreset(preset: TouristTilePreset) {
        val updated = repository.update { state ->
            TouristTileLayoutResolver.applyPreset(
                preset = preset,
                syncToWatch = state.syncToWatch,
                nowMillis = System.currentTimeMillis(),
            )
        }
        publishIfEnabled(updated)
    }

    suspend fun resetToDefault() {
        applyPreset(TouristTilePreset.ALL_SENSORS)
    }

    suspend fun setSyncToWatch(enabled: Boolean) {
        val updated = repository.update { state ->
            state.copy(
                syncToWatch = enabled,
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
        if (enabled) {
            syncPublisher.publish(updated)
        }
    }

    private suspend fun publishIfEnabled(config: TouristTileConfig) {
        if (config.syncToWatch) {
            syncPublisher.publish(config)
        }
    }
}
