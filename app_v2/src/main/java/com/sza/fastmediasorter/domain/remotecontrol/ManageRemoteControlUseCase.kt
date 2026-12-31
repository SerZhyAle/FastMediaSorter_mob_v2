package com.sza.fastmediasorter.domain.remotecontrol

import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** A device of the account that may be asked to control this phone; only a device holding an `e2e-v1` key qualifies. */
data class RemoteControllerCandidate(
    val deviceId: String,
    val deviceName: String,
    val transport: RemoteTransport = RemoteTransport.SERVER,
) {
    val key: RemoteControllerKey get() = RemoteControllerKey(deviceId, transport)
}

/**
 * The account devices read from every exchange entry that carries commands. [complete] holds when every such
 * entry answered, so a device missing from [devices] is really gone; [unreachable] holds when entries were
 * asked and none answered.
 */
data class RemoteControllerCandidates(
    val devices: List<RemoteControllerCandidate>,
    val complete: Boolean,
    val unreachable: Boolean,
)

/**
 * One row of "Who can control": an account device with its rights here. [onAccount] is false only for a controller
 * the account no longer lists - its rights stay until the person removes them (REMOTE-CONTROL rule 9).
 */
data class RemoteControllerChoice(
    val deviceId: String,
    val deviceName: String,
    val grant: RemoteControllerGrant?,
    val onAccount: Boolean = true,
    val transport: RemoteTransport = RemoteTransport.SERVER,
) {
    val key: RemoteControllerKey get() = RemoteControllerKey(deviceId, transport)

    companion object {
        /** Listed devices first with their rights, then every grant the account no longer lists, by name. */
        fun merge(
            candidates: RemoteControllerCandidates,
            grants: List<RemoteControllerGrant>,
        ): List<RemoteControllerChoice> {
            val byKey = grants.associateBy(RemoteControllerGrant::key)
            val listed = candidates.devices.map {
                RemoteControllerChoice(it.deviceId, it.deviceName, byKey[it.key], transport = it.transport)
            }
            val listedKeys = listed.mapTo(HashSet(), RemoteControllerChoice::key)
            val kept = grants.filter { it.key !in listedKeys }
                .map {
                    RemoteControllerChoice(
                        deviceId = it.deviceId,
                        deviceName = it.deviceName,
                        grant = it,
                        onAccount = !candidates.complete,
                        transport = it.transport,
                    )
                }
            return (listed + kept).sortedBy { it.deviceName.lowercase() }
        }
    }
}

/**
 * What the "Accept commands" card and its "Who can control" list read and change: the switch, the grants per
 * controller and class, and the latest log lines. The state itself lives in [RemoteControlRepository]; this class
 * only adds the account directory, which names the devices the person can pick from.
 */
class ManageRemoteControlUseCase @Inject constructor(
    private val repository: RemoteControlRepository,
    private val accounts: ManageExchangeAccountsUseCase,
) {
    val listening: Flow<Boolean> get() = repository.listening

    val grants: Flow<List<RemoteControllerGrant>> get() = repository.grants

    val newDeviceTemplates: Flow<Map<RemoteTransport, Map<String, RemoteAccessLevel>>>
        get() = repository.newDeviceTemplates

    val recentLog: Flow<List<RemoteCommandLogEntry>> get() = repository.recentLog

    val firstSignInPrompted: Flow<Boolean> get() = repository.firstSignInPrompted

    val refusalReofferDismissed: Flow<Boolean> get() = repository.refusalReofferDismissed

    val optedInViaPrompt: Flow<Boolean> get() = repository.optedInViaPrompt

    val offeredDeviceIds: Flow<Set<String>> get() = repository.offeredDeviceIds

    val lastView: Flow<String> get() = repository.lastView

    val lastPickedTargetId: Flow<String?> get() = repository.lastPickedTargetId

    /** Whether a held exchange entry can carry commands at all; without one the switch has nothing to listen to. */
    val canListen: Flow<Boolean>
        get() = accounts.entries.map { entries -> entries.any(DeviceExchangeAccountEntry::acceptsCommands) }

    suspend fun setListening(on: Boolean) = repository.setListening(on)

    suspend fun isPersonalMode(): Boolean = repository.isPersonalMode()

    suspend fun setLastView(view: String) = repository.setLastView(view)

    suspend fun setLastPickedTargetId(deviceId: String?) = repository.setLastPickedTargetId(deviceId)

    /** The account's other devices that hold a key, read from each entry that carries commands. */
    suspend fun candidates(): RemoteControllerCandidates {
        val entries = accounts.entries.first()
        val asked = entries.filter(DeviceExchangeAccountEntry::acceptsCommands)
        val ownIds = entries.mapTo(HashSet(), DeviceExchangeAccountEntry::deviceId)
        val found = LinkedHashMap<String, RemoteControllerCandidate>()
        var answered = 0
        for (entry in asked) {
            val call = accounts.directory(entry)
            if (call !is ExchangeServerCall.Done) continue
            answered++
            call.value.devices
                .filter { it.canReceiveSealed && it.deviceId !in ownIds }
                .forEach { found.putIfAbsent(it.deviceId, RemoteControllerCandidate(it.deviceId, it.deviceName)) }
        }
        return RemoteControllerCandidates(
            devices = found.values.toList(),
            complete = asked.isNotEmpty() && answered == asked.size,
            unreachable = asked.isNotEmpty() && answered == 0,
        )
    }

    /** A new grant carries only `safe` with `always` (REMOTE-CONTROL rules 9 and 10). */
    suspend fun grant(
        deviceId: String,
        deviceName: String,
        transport: RemoteTransport = RemoteTransport.SERVER,
    ) = repository.grant(deviceId, deviceName, transport)

    suspend fun revoke(deviceId: String, transport: RemoteTransport = RemoteTransport.SERVER) =
        repository.revoke(deviceId, transport)

    suspend fun revokeCarrier(transport: RemoteTransport) = repository.revokeCarrier(transport)

    suspend fun applyCommandLevels(updates: List<RemoteControllerVerbUpdate>) =
        repository.applyCommandLevels(updates)

    suspend fun applyGrantChanges(
        updates: List<RemoteControllerVerbUpdate>,
        templateUpdates: List<RemoteNewDeviceTemplateUpdate>,
    ) = repository.applyGrantChanges(updates, templateUpdates)

    suspend fun restoreGrants(snapshots: Map<RemoteControllerKey, RemoteControllerGrant?>) =
        repository.restoreGrants(snapshots)

    suspend fun restoreGrantSnapshots(
        grantSnapshots: Map<RemoteControllerKey, RemoteControllerGrant?>,
        templateSnapshots: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
    ) = repository.restoreGrantSnapshots(grantSnapshots, templateSnapshots)

    suspend fun reconcileControllers(
        transport: RemoteTransport,
        trusted: List<RemoteTrustedController>,
        changedKeyDeviceIds: Set<String>,
        complete: Boolean,
    ): List<RemoteControllerGrant> = repository.reconcileControllers(transport, trusted, changedKeyDeviceIds, complete)

    /**
     * REMOTE-CONTROL 0.15 rule 8 "Yes": turns listening on and grants current `e2e-v1` devices `safe` / `always`
     * only, recording each offered id so only devices joining later can trigger a one-time follow-up offer.
     */
    suspend fun enableWithCurrentDevices(extraControllers: List<RemoteControllerCandidate> = emptyList()) {
        repository.setListening(true)
        repository.markFirstSignInPrompted(accepted = true)
        val found = (candidates().devices + extraControllers).distinctBy(RemoteControllerCandidate::key)
        found.forEach { repository.grant(it.deviceId, it.deviceName, it.transport) }
        repository.markDevicesOffered(found.mapTo(HashSet()) { it.key.offerToken() })
    }

    suspend fun declineFirstSignInPrompt() = repository.markFirstSignInPrompted(accepted = false)

    suspend fun dismissRefusalReoffer() = repository.markRefusalReofferDismissed()

    suspend fun acceptNewDeviceOffer(key: RemoteControllerKey, deviceName: String) {
        repository.grant(key.deviceId, deviceName, key.transport)
        repository.markDevicesOffered(setOf(key.offerToken()))
    }

    suspend fun dismissNewDeviceOffer(key: RemoteControllerKey) =
        repository.markDevicesOffered(setOf(key.offerToken()))
}
