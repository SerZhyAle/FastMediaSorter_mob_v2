package com.sza.fastmediasorter.domain.remotecontrol

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Device-only remote-control state: the switch, the grants, the replay ring and the command log. */
interface RemoteControlRepository {
    val listening: Flow<Boolean>
    val grants: Flow<List<RemoteControllerGrant>>
    val recentLog: Flow<List<RemoteCommandLogEntry>>
    val firstSignInPrompted: Flow<Boolean> get() = flowOf(false)
    val refusalReofferDismissed: Flow<Boolean> get() = flowOf(false)
    val optedInViaPrompt: Flow<Boolean> get() = flowOf(false)
    val offeredDeviceIds: Flow<Set<String>> get() = flowOf(emptySet())
    val lastView: Flow<String> get() = flowOf("control")
    val lastPickedTargetId: Flow<String?> get() = flowOf(null)

    suspend fun setListening(on: Boolean)

    suspend fun setLastView(view: String) = Unit

    suspend fun setLastPickedTargetId(deviceId: String?) = Unit

    suspend fun markFirstSignInPrompted(accepted: Boolean) = Unit

    suspend fun markRefusalReofferDismissed() = Unit

    suspend fun markDevicesOffered(deviceIds: Set<String>) = Unit

    suspend fun grant(deviceId: String, deviceName: String)

    suspend fun revoke(deviceId: String)

    /** Atomically applies per-command level updates across one or more controllers. */
    suspend fun applyCommandLevels(updates: List<RemoteControllerVerbUpdate>)

    /** Restores exact prior grants (or revokes when snapshot is null) for undo. */
    suspend fun restoreGrants(snapshots: Map<String, RemoteControllerGrant?>)

    suspend fun findAnswered(controllerId: String, requestId: String): RemoteCommandAnswer?

    suspend fun recordAnswered(
        controllerId: String,
        requestId: String,
        answer: RemoteCommandAnswer,
        keepUntilMillis: Long,
    )

    suspend fun appendLog(entry: RemoteCommandLogEntry)
}
