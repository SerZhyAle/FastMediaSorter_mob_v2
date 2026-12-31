package com.sza.fastmediasorter.domain.model

import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import java.util.Locale

/** Pure directory snapshot passed from UI/ViewModel into personal-device mapping without importing data types. */
data class MyDevicesDirectorySnapshot(
    val devices: List<SftpRendezvousDevice>,
    val resourceDeviceIds: Set<String>,
    val resourceCountsByDeviceId: Map<String, Int> = emptyMap(),
    val driveCountsByDeviceId: Map<String, Int> = emptyMap(),
    val folderCountsByDeviceId: Map<String, Int> = emptyMap(),
)

/**
 * One device row rendered in "My devices" personal-mode section (`WINDOW.md` 0.29 section 4a).
 * Never carries server address, login, password, or permission level.
 */
data class LinkedDeviceRowUi(
    val oneBasedIndex: Int,
    val entryIdentity: String,
    val deviceId: String,
    val deviceName: String,
    val product: String,
    val platform: String?,
    val isOnline: Boolean,
    val lastSeenMs: Long?,
    val supportsCommandV1: Boolean,
    val supportsCircleV1: Boolean,
    val offersStorage: Boolean,
    val keyChanged: Boolean,
    val needsProgramUpdate: Boolean,
    val driveCount: Int = 0,
    val folderCount: Int = 0,
)

/**
 * One computer card grouping all linked programs on the same host in "My devices".
 * Exposes one primary storage program ("Open files") while keeping individual programs under an expand arrow.
 */
data class LinkedComputerCardUi(
    val oneBasedIndex: Int,
    val entryIdentity: String,
    val computerName: String,
    val isOnline: Boolean,
    val lastSeenMs: Long?,
    val driveCount: Int,
    val primaryStorageProgram: LinkedDeviceRowUi?,
    val primaryControlProgram: LinkedDeviceRowUi?,
    val hasKeyChanged: Boolean,
    val isOldRecord: Boolean,
    val programs: List<LinkedDeviceRowUi>,
    val folderCount: Int = 0,
) {
    val stableKey: String get() = "$entryIdentity|${computerName.lowercase(Locale.ROOT)}"
}

/** Loading state for the linked-devices list in "My devices". */
enum class MyDevicesLoadState {
    LOADING,
    ERROR,
    READY,
}

/** Snapshot of the personal-mode UI section of `MyDevicesActivity`. */
data class MyDevicesPersonalUiState(
    val isPersonalMode: Boolean = false,
    val hasMemberAccount: Boolean = false,
    val linkedDevices: List<LinkedDeviceRowUi> = emptyList(),
    val linkedComputers: List<LinkedComputerCardUi> = emptyList(),
    val oldComputerRecords: List<LinkedComputerCardUi> = emptyList(),
    val legacyDevices: List<LinkedDeviceRowUi> = emptyList(),
    val showEmptyState: Boolean = false,
    val loadState: MyDevicesLoadState = MyDevicesLoadState.READY,
    val showUpgradeOffer: Boolean = false,
    val showServerUpdateNotice: Boolean = false,
    val serverUpdateNames: List<String> = emptyList(),
    val showDroppedOutNotice: Boolean = false,
    val isBehindCircle: Boolean = false,
    val recentRequests: List<RemoteCommandLogEntry> = emptyList(),
    val deviceNamesById: Map<String, String> = emptyMap(),
)
