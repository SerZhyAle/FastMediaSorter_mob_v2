package com.sza.fastmediasorter.data.remotecontrol

import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerVerbUpdate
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

    override suspend fun grant(deviceId: String, deviceName: String) = decisions.updateGrants { current, specs ->
        if (current.any { it.deviceId == deviceId }) {
            current
        } else {
            current + RemoteControllerGrant.defaultFor(deviceId, deviceName, specs)
        }
    }

    override suspend fun revoke(deviceId: String) = decisions.updateGrants { current, _ ->
        current.filterNot { it.deviceId == deviceId }
    }

    override suspend fun applyCommandLevels(updates: List<RemoteControllerVerbUpdate>) {
        if (updates.isEmpty()) return
        decisions.updateGrants { current, specs ->
            val byId = current.associateBy(RemoteControllerGrant::deviceId).toMutableMap()
            for (update in updates) {
                val updated = RemoteCommandGrantTable.applyVerbUpdates(
                    current = byId[update.deviceId],
                    deviceId = update.deviceId,
                    deviceName = update.deviceName,
                    changes = update.changes,
                    allSpecs = specs,
                )
                if (updated == null) {
                    byId.remove(update.deviceId)
                } else {
                    byId[update.deviceId] = updated
                }
            }
            byId.values.toList()
        }
    }

    override suspend fun restoreGrants(snapshots: Map<String, RemoteControllerGrant?>) {
        if (snapshots.isEmpty()) return
        decisions.updateGrants { current, _ ->
            val byId = current.associateBy(RemoteControllerGrant::deviceId).toMutableMap()
            for ((deviceId, snapshot) in snapshots) {
                if (snapshot == null) {
                    byId.remove(deviceId)
                } else {
                    byId[deviceId] = snapshot
                }
            }
            byId.values.toList()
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
