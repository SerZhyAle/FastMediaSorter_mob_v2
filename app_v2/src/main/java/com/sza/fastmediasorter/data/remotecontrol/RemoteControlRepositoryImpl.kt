package com.sza.fastmediasorter.data.remotecontrol

import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerSummary
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerVerbUpdate
import com.sza.fastmediasorter.domain.remotecontrol.RemoteNewDeviceTemplateUpdate
import com.sza.fastmediasorter.domain.remotecontrol.RemoteTrustedController
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class RemoteControlRepositoryImpl @Inject constructor(
    private val decisions: RemoteControlDecisionStore,
    private val ring: RemoteCommandRing,
    private val log: RemoteCommandLog,
    // Provider avoids a DI cycle with verbs that inject RemoteControlRepository.
    private val handlers: Provider<Set<@JvmSuppressWildcards RemoteVerbHandler>>,
    private val accountStore: DeviceExchangeAccountStore,
    private val circleStore: DeviceExchangeCircleStore,
) : RemoteControlRepository {
    override val listening: Flow<Boolean> = decisions.listening
    override val grants: Flow<List<RemoteControllerGrant>> = decisions.grants.onStart { ensureMigratedSafely() }
    override val newDeviceTemplates: Flow<Map<RemoteTransport, Map<String, RemoteAccessLevel>>> =
        decisions.newDeviceTemplates
    override val recentLog: Flow<List<RemoteCommandLogEntry>> = log.entries.onStart { log.refresh() }
    override val firstSignInPrompted: Flow<Boolean> = decisions.firstSignInPrompted
    override val refusalReofferDismissed: Flow<Boolean> = decisions.refusalReofferDismissed
    override val optedInViaPrompt: Flow<Boolean> = decisions.optedInViaPrompt
    override val offeredDeviceIds: Flow<Set<String>> = decisions.offeredDeviceIds
    override val lastView: Flow<String> = decisions.lastView
    override val lastPickedTargetId: Flow<String?> = decisions.lastPickedTargetId

    override suspend fun setListening(on: Boolean) = decisions.setListening(on)

    override suspend fun isPersonalMode(): Boolean =
        accountStore.snapshot().any { entry -> circleStore.state(entry.deviceId).mode == CircleMode.PERSONAL }

    override suspend fun setLastView(view: String) = decisions.setLastView(view)

    override suspend fun setLastPickedTargetId(deviceId: String?) = decisions.setLastPickedTargetId(deviceId)

    override suspend fun markFirstSignInPrompted(accepted: Boolean) = decisions.markFirstSignInPrompted(accepted)

    override suspend fun markRefusalReofferDismissed() = decisions.markRefusalReofferDismissed()

    override suspend fun markDevicesOffered(deviceIds: Set<String>) = decisions.markDevicesOffered(deviceIds)

    override suspend fun grant(deviceId: String, deviceName: String, transport: RemoteTransport) =
        decisions.grantController(deviceId, deviceName, transport)

    override suspend fun revoke(deviceId: String, transport: RemoteTransport) =
        decisions.revokeController(deviceId, transport)

    override suspend fun revokeCarrier(transport: RemoteTransport) =
        decisions.revokeCarrierScope(transport)

    override suspend fun applyCommandLevels(updates: List<RemoteControllerVerbUpdate>) =
        decisions.applyGrantChanges(updates, emptyList())

    override suspend fun applyGrantChanges(
        updates: List<RemoteControllerVerbUpdate>,
        templateUpdates: List<RemoteNewDeviceTemplateUpdate>,
    ) = decisions.applyGrantChanges(updates, templateUpdates)

    override suspend fun restoreGrants(snapshots: Map<RemoteControllerKey, RemoteControllerGrant?>) =
        decisions.restoreGrantSnapshots(snapshots, emptyMap())

    override suspend fun restoreGrantSnapshots(
        grantSnapshots: Map<RemoteControllerKey, RemoteControllerGrant?>,
        templateSnapshots: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
    ) = decisions.restoreGrantSnapshots(grantSnapshots, templateSnapshots)

    override suspend fun clearNewDeviceTemplates() = decisions.clearNewDeviceTemplates()

    override suspend fun reconcileControllers(
        transport: RemoteTransport,
        trusted: List<RemoteTrustedController>,
        changedKeyDeviceIds: Set<String>,
        complete: Boolean,
    ): List<RemoteControllerGrant> {
        // Preserve grants_v3 and new-devices untouched while in personal mode (REMOTE-CONTROL 0.29 rule 35).
        val inherited = if (isPersonalMode()) {
            emptyList()
        } else {
            decisions.reconcileControllers(transport, trusted, changedKeyDeviceIds, complete)
        }
        if (inherited.isEmpty()) return emptyList()
        val specs = handlers.get().map(RemoteVerbHandler::spec)
        val groups = RemoteCommandGrantTable.buildGroups(specs)
        for (grant in inherited) {
            val reason = when (RemoteCommandGrantTable.summarizeDevice(grant, groups, specs)) {
                RemoteControllerSummary.ALL -> RemoteCommandLogEntry.REASON_INHERITED_ALL
                RemoteControllerSummary.SAFE -> RemoteCommandLogEntry.REASON_INHERITED_SAFE
                else -> RemoteCommandLogEntry.REASON_INHERITED_CUSTOM
            }
            Timber.i(
                "RemoteControl: auto-inherited %s for %s (%s) on %s",
                reason,
                grant.deviceName,
                grant.deviceId,
                grant.transport.wire,
            )
            log.append(
                RemoteCommandLogEntry(
                    timeMillis = System.currentTimeMillis(),
                    controllerName = grant.deviceName,
                    deviceId = grant.deviceId,
                    verified = true,
                    verb = RemoteCommandLogEntry.VERB_NEW_DEVICE_INHERITED,
                    riskClass = null,
                    status = RemoteCommandAnswer.STATUS_DONE,
                    reason = reason,
                ),
            )
        }
        return inherited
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
