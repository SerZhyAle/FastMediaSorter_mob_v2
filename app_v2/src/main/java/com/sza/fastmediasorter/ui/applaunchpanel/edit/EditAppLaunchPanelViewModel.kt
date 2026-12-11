package com.sza.fastmediasorter.ui.applaunchpanel.edit

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.domain.model.AppLaunchPanelTile
import com.sza.fastmediasorter.domain.model.AppLaunchPanelTileType
import com.sza.fastmediasorter.domain.model.AppLaunchPanelTileUi
import com.sza.fastmediasorter.domain.model.panel.AppLaunchPanelRouteTarget
import com.sza.fastmediasorter.domain.repository.AppLaunchPanelRepository
import com.sza.fastmediasorter.domain.usecase.panel.ResetAppLaunchPanelUseCase
import com.sza.fastmediasorter.domain.usecase.panel.ResolveAppLaunchPanelTilesUseCase
import com.sza.fastmediasorter.domain.usecase.panel.ResolvePanelRouteAvailabilityUseCase
import com.sza.fastmediasorter.domain.usecase.panel.SeedDefaultAppLaunchPanelUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A removed tile together with the name it was shown under, carried until Undo expires. */
data class RemovedPanelTile(val tile: AppLaunchPanelTile, val label: String)

/**
 * Holds the resolved 15-slot Edit-panel grid and applies slot mutations through the repository.
 * All persistence runs in [viewModelScope]; the Activity only renders state and forwards intents.
 */
@HiltViewModel
class EditAppLaunchPanelViewModel @Inject constructor(
    resolveTiles: ResolveAppLaunchPanelTilesUseCase,
    private val repository: AppLaunchPanelRepository,
    private val resetPanelUseCase: ResetAppLaunchPanelUseCase,
    private val seed: SeedDefaultAppLaunchPanelUseCase,
    private val resolveRouteAvailability: ResolvePanelRouteAvailabilityUseCase,
) : ViewModel() {

    val tiles: StateFlow<List<AppLaunchPanelTileUi>> =
        resolveTiles().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // A Channel, not a StateFlow: each pick is a one-off notice, and one delivered after the host
    // was recreated must not replay on the next collection.
    private val switchedOffRoutePins = Channel<String>(Channel.BUFFERED)

    /**
     * Route key of a feature the user just pinned while its program is switched off. The panel draws
     * such a slot empty (S4828), so without this notice the pick would end in silence.
     */
    val switchedOffRoutePinned: Flow<String> = switchedOffRoutePins.receiveAsFlow()

    private val removals = Channel<RemovedPanelTile>(Channel.BUFFERED)

    /** Each tile just taken off the panel, so the host can offer to put it back. */
    val removedTiles: Flow<RemovedPanelTile> = removals.receiveAsFlow()

    init {
        // The editor is also reachable from Settings before the panel was ever shown; without this the
        // default set is not created yet and every slot renders empty. A no-op once any tile exists.
        viewModelScope.launch { seed() }
    }

    /** Pins [packageName] as an external-app tile in [slot], overwriting any existing tile there. */
    fun addAppToSlot(slot: Int, packageName: String) {
        viewModelScope.launch {
            repository.setTile(
                AppLaunchPanelTile(
                    slotIndex = slot,
                    type = AppLaunchPanelTileType.EXTERNAL_APP,
                    targetId = packageName,
                    labelOverride = null,
                    addedAt = System.currentTimeMillis()
                )
            )
        }
    }

    /** Pins one of our own features as an INTERNAL_ROUTE tile in [slot] (`fn:<routeKey>`). */
    fun addInternalFeatureToSlot(slot: Int, routeKey: String) {
        viewModelScope.launch {
            storeRouteTile(slot, AppLaunchPanelRouteTarget.Feature(routeKey))
            val availability = resolveRouteAvailability(routeKey)
            if (availability.availableInBuild && !availability.enabledAtRuntime) {
                switchedOffRoutePins.send(routeKey)
            }
        }
    }

    /** Pins a curated OS shortcut as an INTERNAL_ROUTE tile in [slot] (`os:<targetKey>`). */
    fun addOsShortcutToSlot(slot: Int, targetKey: String) {
        persistRouteTile(slot, AppLaunchPanelRouteTarget.OsShortcut(targetKey))
    }

    /** Pins a specific resource as an INTERNAL_ROUTE tile in [slot] (`resource:<id>`). */
    fun addResourceToSlot(slot: Int, resourceId: Long) {
        persistRouteTile(slot, AppLaunchPanelRouteTarget.Resource(resourceId))
    }

    private fun persistRouteTile(slot: Int, target: AppLaunchPanelRouteTarget) {
        viewModelScope.launch { storeRouteTile(slot, target) }
    }

    private suspend fun storeRouteTile(slot: Int, target: AppLaunchPanelRouteTarget) {
        repository.setTile(
            AppLaunchPanelTile(
                slotIndex = slot,
                type = AppLaunchPanelTileType.INTERNAL_ROUTE,
                targetId = target.encode(),
                labelOverride = null,
                addedAt = System.currentTimeMillis()
            )
        )
    }

    /** Empties [slot] and reports it on [removedTiles]; [label] is the name the user saw on the tile. */
    fun removeTile(slot: Int, label: String) {
        viewModelScope.launch {
            val stored = repository.observeTiles().first().firstOrNull { it.slotIndex == slot } ?: return@launch
            repository.removeTile(slot)
            removals.send(RemovedPanelTile(stored, label))
        }
    }

    /** Undo of [removeTile]. A slot filled again in the meantime keeps its new tile. */
    fun restoreTile(tile: AppLaunchPanelTile) {
        viewModelScope.launch {
            if (repository.observeTiles().first().none { it.slotIndex == tile.slotIndex }) {
                repository.setTile(tile)
            }
        }
    }

    /** Clears every slot and re-applies the install-time default set (S0663). */
    fun resetPanel() {
        viewModelScope.launch { resetPanelUseCase() }
    }

    fun moveTile(from: Int, to: Int) {
        if (from == to) return
        viewModelScope.launch { repository.moveTile(from, to) }
    }
}
