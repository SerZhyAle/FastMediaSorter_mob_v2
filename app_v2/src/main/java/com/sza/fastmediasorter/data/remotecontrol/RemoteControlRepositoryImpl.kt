package com.sza.fastmediasorter.data.remotecontrol

import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerVerbUpdate
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RemoteControlRepositoryImpl @Inject constructor(
    private val decisions: RemoteControlDecisionStore,
    private val ring: RemoteCommandRing,
    private val log: RemoteCommandLog,
) : RemoteControlRepository {
    override val listening: Flow<Boolean> = decisions.listening
    override val grants: Flow<List<RemoteControllerGrant>> = decisions.grants.onStart { ensureMigratedSafely() }
    override val recentLog: Flow<List<RemoteCommandLogEntry>> = log.entries.onStart { log.refresh() }
    override val firstSignInPrompted: Flow<Boolean> = decisions.firstSignInPrompted
    override val refusalReofferDismissed: Flow<Boolean> = decisions.refusalReofferDismissed
    override val optedInViaPrompt: Flow<Boolean> = decisions.optedInViaPrompt
    override val offeredDeviceIds: Flow<Set<String>> = decisions.offeredDeviceIds
    override val lastView: Flow<String> = decisions.lastView
    override val lastPickedTargetId: Flow<String?> = decisions.lastPickedTargetId

    override suspend fun setListening(on: Boolean) = decisions.setListening(on)

    override suspend fun setLastView(view: String) = decisions.setLastView(view)

    override suspend fun setLastPickedTargetId(deviceId: String?) = decisions.setLastPickedTargetId(deviceId)

    override suspend fun markFirstSignInPrompted(accepted: Boolean) = decisions.markFirstSignInPrompted(accepted)

    override suspend fun markRefusalReofferDismissed() = decisions.markRefusalReofferDismissed()

    override suspend fun markDevicesOffered(deviceIds: Set<String>) = decisions.markDevicesOffered(deviceIds)

    override suspend fun grant(deviceId: String, deviceName: String, transport: RemoteTransport) =
        decisions.updateGrants { current, specs ->
            val key = RemoteControllerKey(deviceId, transport)
            if (current.any { it.key == key }) {
                current
            } else {
                current + RemoteControllerGrant.defaultFor(deviceId, deviceName, specs, transport)
            }
        }

    override suspend fun revoke(deviceId: String, transport: RemoteTransport) =
        decisions.updateGrants { current, _ ->
            val key = RemoteControllerKey(deviceId, transport)
            current.filterNot { it.key == key }
        }

    override suspend fun revokeCarrier(transport: RemoteTransport) =
        decisions.updateGrants { current, _ ->
            current.filterNot { it.transport == transport }
        }

    override suspend fun applyCommandLevels(updates: List<RemoteControllerVerbUpdate>) {
        if (updates.isEmpty()) return
        decisions.updateGrants { current, specs ->
            val byKey = current.associateBy(RemoteControllerGrant::key).toMutableMap()
            for (update in updates) {
                val updated = RemoteCommandGrantTable.applyVerbUpdates(
                    current = byKey[update.key],
                    deviceId = update.deviceId,
                    deviceName = update.deviceName,
                    changes = update.changes,
                    allSpecs = specs,
                    transport = update.transport,
                )
                if (updated == null) {
                    byKey.remove(update.key)
                } else {
                    byKey[update.key] = updated
                }
            }
            byKey.values.toList()
        }
    }

    override suspend fun restoreGrants(snapshots: Map<RemoteControllerKey, RemoteControllerGrant?>) {
        if (snapshots.isEmpty()) return
        decisions.updateGrants { current, _ ->
            val byKey = current.associateBy(RemoteControllerGrant::key).toMutableMap()
            for ((key, snapshot) in snapshots) {
                if (snapshot == null) {
                    byKey.remove(key)
                } else {
                    byKey[key] = snapshot
                }
            }
            byKey.values.toList()
        }
    }

    private suspend fun ensureMigratedSafely() {
        try {
            decisions.ensureMigrated()
        } catch (error: IOException) {
            Timber.w(error, "Could not persist remote-control grant migration")
        }
    }

    override suspend fun findAnswered(controllerId: String, requestId: String): RemoteCommandAnswer? =
        ring.find(controllerId, requestId)

    override suspend fun recordAnswered(
        controllerId: String,
        requestId: String,
        answer: RemoteCommandAnswer,
        keepUntilMillis: Long,
    ) = ring.record(controllerId, requestId, answer, keepUntilMillis)

    override suspend fun appendLog(entry: RemoteCommandLogEntry) = log.append(entry)
}
