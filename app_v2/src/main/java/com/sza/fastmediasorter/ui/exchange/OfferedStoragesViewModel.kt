package com.sza.fastmediasorter.ui.exchange

import androidx.lifecycle.ViewModel
import com.sza.core.exchange.offered.DeviceStorage
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.core.exchange.offered.OfferedMutation
import com.sza.core.exchange.offered.OfferedState
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.domain.usecase.exchange.ManageOfferedStoragesUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.OfferedStoragePermissionRequirement
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

/**
 * Stable element IDs for the P10a "What is open to my devices" screen (`WINDOW.md` 0.29 section 3 & 4b).
 */
object OfferedStorageElementIds {
    const val SCREEN = "offered-screen"
    const val LIST = "offered-list"
    const val ADD_DRIVE = "offered-add-drive"
    const val ADD_FOLDER = "offered-add-folder"
    const val ADD_ALL_DRIVES = "offered-add-all-drives"
    const val SHOW_ALL_STORAGES = "offered-show-all-storages"
    const val NEW_DRIVE_OFFER = "offered-new-drive-offer"
    const val EMPTY = "offered-empty"

    fun entry(oneBasedIndex: Int): String = "offered-entry.$oneBasedIndex"
    fun readOnly(oneBasedIndex: Int): String = "offered-entry.$oneBasedIndex.read-only"
    fun rename(oneBasedIndex: Int): String = "offered-entry.$oneBasedIndex.rename"
    fun remove(oneBasedIndex: Int): String = "offered-entry.$oneBasedIndex.remove"
}

/** One row in `offered-list` carrying its 1-based contract position so DiffUtil rebinds shifted IDs. */
data class OfferedStorageRowUi(
    val oneBasedIndex: Int,
    val entry: OfferedEntry,
)

/** Complete UI state snapshot for `offered-screen` (P10a). */
data class OfferedStoragesUiState(
    val isAvailable: Boolean = true,
    val isCustom: Boolean = false,
    val hasPreLinkShare: Boolean = false,
    val rows: List<OfferedStorageRowUi> = emptyList(),
    val pendingOffers: List<DeviceStorage> = emptyList(),
    val showAddAllDrives: Boolean = false,
    val isEmpty: Boolean = false,
    val permissionRequirement: OfferedStoragePermissionRequirement = OfferedStoragePermissionRequirement.GRANTED,
)

/**
 * ViewModel for `OfferedStoragesActivity` (`offered-screen`, `REMOTE-CONTROL` 0.29 rule 33 P10a).
 *
 * Applies every edit immediately through [ManageOfferedStoragesUseCase] so the screen stays strictly
 * local-only (P11) and never requires a Save, OK, or Refresh button.
 */
@HiltViewModel
class OfferedStoragesViewModel internal constructor(
    private val manageOfferedStoragesUseCase: ManageOfferedStoragesUseCase,
    private val isServerAvailable: () -> Boolean,
) : ViewModel() {

    @Inject
    constructor(
        manageOfferedStoragesUseCase: ManageOfferedStoragesUseCase,
        mediaCapabilities: MediaCapabilities,
        capabilityAvailability: CapabilityAvailability,
    ) : this(
        manageOfferedStoragesUseCase = manageOfferedStoragesUseCase,
        isServerAvailable = { capabilityAvailability.isSftpServerAvailable(mediaCapabilities) },
    )

    private val mutableUiState = MutableStateFlow(buildUiState())
    val uiState: StateFlow<OfferedStoragesUiState> = mutableUiState.asStateFlow()

    /** Emits whenever local P10a edits or storage mount/unmount events occur so the screen updates live. */
    val storageChanges: StateFlow<Long> get() = manageOfferedStoragesUseCase.changes

    fun refresh() {
        mutableUiState.value = buildUiState()
    }

    fun onStoragesMayHaveChanged() {
        manageOfferedStoragesUseCase.notifyStoragesChanged()
        refresh()
    }

    fun fallbackFolderName(uri: String): String? = manageOfferedStoragesUseCase.fallbackFolderName(uri)

    fun addStorage(storage: DeviceStorage): OfferedMutation =
        applyMutation { manageOfferedStoragesUseCase.add(storage.path, storage.name) }

    fun addFolder(path: String, name: String): OfferedMutation =
        applyMutation { manageOfferedStoragesUseCase.add(path, name) }

    fun renameEntry(id: String, name: String): OfferedMutation =
        applyMutation { manageOfferedStoragesUseCase.rename(id, name) }

    fun setEntryReadOnly(id: String, readOnly: Boolean): OfferedMutation =
        applyMutation { manageOfferedStoragesUseCase.setReadOnly(id, readOnly) }

    fun removeEntry(id: String): OfferedMutation =
        applyMutation { manageOfferedStoragesUseCase.remove(id) }

    fun addAllStorages(): OfferedMutation =
        applyMutation { manageOfferedStoragesUseCase.addAllStorages() }

    fun showAllStorages(): OfferedMutation =
        applyMutation { manageOfferedStoragesUseCase.showAllStorages() }

    private fun applyMutation(action: () -> OfferedMutation): OfferedMutation {
        if (!isServerAvailable()) {
            refresh()
            return OfferedMutation.INVALID
        }
        val result = action()
        refresh()
        return result
    }

    private fun buildUiState(): OfferedStoragesUiState {
        if (!isServerAvailable()) {
            return OfferedStoragesUiState(isAvailable = false)
        }
        val entries = manageOfferedStoragesUseCase.entries
        val isCustom = manageOfferedStoragesUseCase.state is OfferedState.Custom
        val pending = manageOfferedStoragesUseCase.offeredToAdd()
        return OfferedStoragesUiState(
            isAvailable = true,
            isCustom = isCustom,
            hasPreLinkShare = manageOfferedStoragesUseCase.hasPreLinkCustomShare(),
            rows = entries.mapIndexed { index, entry ->
                OfferedStorageRowUi(oneBasedIndex = index + 1, entry = entry)
            },
            pendingOffers = pending,
            showAddAllDrives = manageOfferedStoragesUseCase.canAddAllStorages(),
            isEmpty = manageOfferedStoragesUseCase.isEmpty,
            permissionRequirement = manageOfferedStoragesUseCase.storagePermissionRequirement(),
        )
    }
}
