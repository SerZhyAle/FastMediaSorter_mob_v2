package com.sza.fastmediasorter.domain.model

import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry

/** Pure directory snapshot passed from UI/ViewModel into personal-device mapping without importing data types. */
data class MyDevicesDirectorySnapshot(
    val devices: List<SftpRendezvousDevice>,
    val resourceDeviceIds: Set<String>,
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
)

/** Snapshot of the personal-mode UI section of `MyDevicesActivity`. */
data class MyDevicesPersonalUiState(
    val isPersonalMode: Boolean = false,
    val hasMemberAccount: Boolean = false,
    val linkedDevices: List<LinkedDeviceRowUi> = emptyList(),
    val legacyDevices: List<LinkedDeviceRowUi> = emptyList(),
    val showEmptyState: Boolean = false,
    val showUpgradeOffer: Boolean = false,
    val showServerUpdateNotice: Boolean = false,
    val recentRequests: List<RemoteCommandLogEntry> = emptyList(),
    val deviceNamesById: Map<String, String> = emptyMap(),
)
