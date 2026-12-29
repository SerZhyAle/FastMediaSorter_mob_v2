package com.sza.fastmediasorter.domain.remotecontrol

import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Device-only remote-control state: the switch, the grants, the replay ring and the command log. */
interface RemoteControlRepository {
    val listening: Flow<Boolean>
    val grants: Flow<List<RemoteControllerGrant>>
    val newDeviceTemplates: Flow<Map<RemoteTransport, Map<String, RemoteAccessLevel>>> get() = flowOf(emptyMap())
    val recentLog: Flow<List<RemoteCommandLogEntry>>
    val firstSignInPrompted: Flow<Boolean> get() = flowOf(false)
    val refusalReofferDismissed: Flow<Boolean> get() = flowOf(false)
    val optedInViaPrompt: Flow<Boolean> get() = flowOf(false)
    val offeredDeviceIds: Flow<Set<String>> get() = flowOf(emptySet())
    val lastView: Flow<String> get() = flowOf("control")
    val lastPickedTargetId: Flow<String?> get() = flowOf(null)

    suspend fun setListening(on: Boolean)

    /** True when any held exchange account entry operates in `personal` access mode (REMOTE-CONTROL 0.29). */
    suspend fun isPersonalMode(): Boolean = false

    suspend fun setLastView(view: String) = Unit

    suspend fun setLastPickedTargetId(deviceId: String?) = Unit

    suspend fun markFirstSignInPrompted(accepted: Boolean) = Unit

    suspend fun markRefusalReofferDismissed() = Unit

    suspend fun markDevicesOffered(deviceIds: Set<String>) = Unit

    suspend fun grant(
        deviceId: String,
        deviceName: String,
        transport: RemoteTransport = RemoteTransport.SERVER,
    )

    suspend fun revoke(deviceId: String, transport: RemoteTransport = RemoteTransport.SERVER)

    /** Drops all grants belonging to [transport] while leaving other carriers untouched. */
    suspend fun revokeCarrier(transport: RemoteTransport) = Unit

    /** Atomically applies per-command level updates across one or more controllers. */
    suspend fun applyCommandLevels(updates: List<RemoteControllerVerbUpdate>)

    /** Atomically applies per-command controller updates and local new-device template updates together. */
    suspend fun applyGrantChanges(
        updates: List<RemoteControllerVerbUpdate>,
        templateUpdates: List<RemoteNewDeviceTemplateUpdate>,
    ) = applyCommandLevels(updates)

    /** Restores exact prior grants (or revokes when snapshot is null) for undo. */
    suspend fun restoreGrants(snapshots: Map<RemoteControllerKey, RemoteControllerGrant?>)

    /** Atomically restores prior controller grants and local new-device templates together for undo. */
    suspend fun restoreGrantSnapshots(
        grantSnapshots: Map<RemoteControllerKey, RemoteControllerGrant?>,
        templateSnapshots: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
    ) = restoreGrants(grantSnapshots)

    /** Resets all local new-device default templates back to `no-access` (REMOTE-CONTROL 0.26 rule 8). */
    suspend fun clearNewDeviceTemplates() = Unit

    /**
     * Reconciles one carrier's trusted controller list against grants and auto-inherit rules, returning
     * newly created grants that inherited the carrier's local `new-devices` template.
     */
    suspend fun reconcileControllers(
        transport: RemoteTransport,
        trusted: List<RemoteTrustedController>,
        changedKeyDeviceIds: Set<String>,
        complete: Boolean,
    ): List<RemoteControllerGrant> = emptyList()

    suspend fun findAnswered(controllerId: String, requestId: String): RemoteCommandAnswer?

    suspend fun recordAnswered(
        controllerId: String,
        requestId: String,
        answer: RemoteCommandAnswer,
        keepUntilMillis: Long,
    )

    suspend fun appendLog(entry: RemoteCommandLogEntry)
}
