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

    suspend fun setListening(on: Boolean)

    suspend fun markFirstSignInPrompted(accepted: Boolean) = Unit

    suspend fun markRefusalReofferDismissed() = Unit

    suspend fun markDevicesOffered(deviceIds: Set<String>) = Unit

    suspend fun grant(deviceId: String, deviceName: String)

    suspend fun revoke(deviceId: String)

    /** [mode] null takes the class away from the controller. */
    suspend fun setClassMode(deviceId: String, riskClass: RemoteRiskClass, mode: RemoteConsentMode?)

    suspend fun findAnswered(controllerId: String, requestId: String): RemoteCommandAnswer?

    suspend fun recordAnswered(
        controllerId: String,
        requestId: String,
        answer: RemoteCommandAnswer,
        keepUntilMillis: Long,
    )

    suspend fun appendLog(entry: RemoteCommandLogEntry)
}
