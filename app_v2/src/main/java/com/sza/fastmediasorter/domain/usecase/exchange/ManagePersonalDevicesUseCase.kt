package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.core.notification.CircleJoinNotifier
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.domain.exchange.CircleLinkCoordinator
import com.sza.fastmediasorter.domain.exchange.PendingSasApproval
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.LinkedDeviceRowUi
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import com.sza.fastmediasorter.domain.model.MyDevicesPersonalUiState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onStart
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates the personal-mode half of "My devices" (`WINDOW.md` 0.29 section 4a):
 * circle-verified device mapping, one-act device removal (`revoke` + secret rotation),
 * incoming 6-digit SAS prompt actions, and clearing coalesced join notices on open.
 */
@Singleton
class ManagePersonalDevicesUseCase @Inject constructor(
    private val circleStore: DeviceExchangeCircleStore,
    private val circleMembership: CircleMembershipManager,
    private val circleLinkCoordinator: CircleLinkCoordinator,
    private val circleJoinNotifier: CircleJoinNotifier,
) {
    val circleStateChanges: Flow<String>
        get() = circleStore.stateChanges.onStart { emit("") }

    val pendingSasApproval: StateFlow<PendingSasApproval?>
        get() = circleLinkCoordinator.pendingSasApproval

    suspend fun buildPersonalState(
        entries: List<DeviceExchangeAccountEntry>,
        directoriesByIdentity: Map<String, MyDevicesDirectorySnapshot>,
        recentLog: List<RemoteCommandLogEntry>,
    ): MyDevicesPersonalUiState {
        val states = LinkedHashMap<String, CircleMembershipState>(entries.size)
        for (entry in entries) {
            states[entry.deviceId] = circleStore.state(entry.deviceId)
        }
        return mapPersonalState(
            entries = entries,
            circleStatesByDeviceId = states,
            directoriesByIdentity = directoriesByIdentity,
            recentLog = recentLog,
            scopeProvider = { entry -> circleMembership.serverScope(entry) },
        )
    }

    /** One-act removal (P14): revokes the peer and rotates the circle secret (`epoch + 1`). */
    suspend fun removeLinkedDevice(
        entry: DeviceExchangeAccountEntry,
        row: LinkedDeviceRowUi,
        directory: MyDevicesDirectorySnapshot?,
    ): Boolean = try {
        circleMembership.removeMember(
            entry = entry,
            targetDeviceId = row.deviceId,
            directory = directory?.devices.orEmpty(),
            nowMs = System.currentTimeMillis(),
        )
        true
    } catch (error: IOException) {
        Timber.w(error, "ManagePersonalDevicesUseCase: removeLinkedDevice failed")
        false
    } catch (error: GeneralSecurityException) {
        Timber.w(error, "ManagePersonalDevicesUseCase: removeLinkedDevice failed")
        false
    } catch (error: IllegalArgumentException) {
        Timber.w(error, "ManagePersonalDevicesUseCase: removeLinkedDevice failed")
        false
    } catch (error: IllegalStateException) {
        error.rethrowIfCancellation()
        Timber.w(error, "ManagePersonalDevicesUseCase: removeLinkedDevice failed")
        false
    }

    suspend fun confirmIncomingSas(sessionId: String): Boolean =
        circleLinkCoordinator.confirmSasApproval(sessionId)

    suspend fun declineIncomingSas(sessionId: String) {
        circleLinkCoordinator.declineSasApproval(sessionId)
    }

    fun clearPendingJoinNotice() {
        circleJoinNotifier.clearPending()
    }

    companion object {
        private const val RECENT_LOG_LIMIT = 20

        /** Pure deterministic mapper for personal-mode rows, P22 notices, and T5 log slice. */
        fun mapPersonalState(
            entries: List<DeviceExchangeAccountEntry>,
            circleStatesByDeviceId: Map<String, CircleMembershipState>,
            directoriesByIdentity: Map<String, MyDevicesDirectorySnapshot>,
            recentLog: List<RemoteCommandLogEntry>,
            scopeProvider: (DeviceExchangeAccountEntry) -> ByteArray,
        ): MyDevicesPersonalUiState {
            val memberEntries = entries.filter { it.mayProduce }
            val isPersonal = memberEntries.any { entry ->
                circleStatesByDeviceId[entry.deviceId]?.mode == CircleMode.PERSONAL
            }
            val serverNeedsUpdate = memberEntries.any { it.circleServerNeedsUpdate }
            val canUpgrade = !isPersonal && memberEntries.any { it.takesPartInCircle }

            val linked = mutableListOf<LinkedDeviceRowUi>()
            val legacy = mutableListOf<LinkedDeviceRowUi>()
            val seenLinkedKeys = LinkedHashSet<String>()
            val seenLegacyKeys = LinkedHashSet<String>()
            val deviceNames = LinkedHashMap<String, String>()

            for (entry in memberEntries) {
                val directory = directoriesByIdentity[entry.identity] ?: continue
                val state = circleStatesByDeviceId[entry.deviceId] ?: CircleMembershipState.strict()
                val scope = scopeProvider(entry)
                val verifiedById = if (state.mode == CircleMode.PERSONAL) {
                    state.devices(
                        directory.devices.map(CircleMembershipManager::toCoreDeviceRecord),
                        scope,
                        entry.deviceId,
                    ).associateBy { it.deviceId }
                } else {
                    emptyMap()
                }

                for (device in directory.devices) {
                    deviceNames[device.deviceId] = device.deviceName
                    if (device.deviceId == entry.deviceId) continue
                    val key = "${entry.identity}|${device.deviceId}"
                    val verified = verifiedById[device.deviceId]
                    if (verified != null) {
                        if (seenLinkedKeys.add(key)) {
                            linked += toRow(
                                oneBasedIndex = linked.size + 1,
                                entryIdentity = entry.identity,
                                device = device,
                                offersStorage = offersStorage(device, directory.resourceDeviceIds),
                                keyChanged = verified.keyChanged,
                                needsProgramUpdate = false,
                            )
                        }
                    } else if (!device.supportsCircleV1 && seenLegacyKeys.add(key)) {
                        legacy += toRow(
                            oneBasedIndex = 0,
                            entryIdentity = entry.identity,
                            device = device,
                            offersStorage = false,
                            keyChanged = false,
                            needsProgramUpdate = true,
                        )
                    }
                }
            }

            val cappedLog = recentLog.takeLast(RECENT_LOG_LIMIT).asReversed()
            return MyDevicesPersonalUiState(
                isPersonalMode = isPersonal,
                hasMemberAccount = memberEntries.isNotEmpty(),
                linkedDevices = linked,
                legacyDevices = legacy,
                showEmptyState = linked.isEmpty(),
                showUpgradeOffer = canUpgrade,
                showServerUpdateNotice = serverNeedsUpdate,
                recentRequests = cappedLog,
                deviceNamesById = deviceNames,
            )
        }

        private fun offersStorage(device: SftpRendezvousDevice, resourceDeviceIds: Set<String>): Boolean =
            device.deviceId in resourceDeviceIds ||
                SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER in device.roles

        private fun toRow(
            oneBasedIndex: Int,
            entryIdentity: String,
            device: SftpRendezvousDevice,
            offersStorage: Boolean,
            keyChanged: Boolean,
            needsProgramUpdate: Boolean,
        ): LinkedDeviceRowUi = LinkedDeviceRowUi(
            oneBasedIndex = oneBasedIndex,
            entryIdentity = entryIdentity,
            deviceId = device.deviceId,
            deviceName = device.deviceName,
            product = device.product,
            platform = device.platform,
            isOnline = device.isOnline,
            lastSeenMs = device.lastSeenMs ?: device.updatedAtMs.takeIf { it > 0L },
            supportsCommandV1 = SftpRendezvousDevice.CAPABILITY_COMMAND_V1 in device.capabilities,
            supportsCircleV1 = device.supportsCircleV1,
            offersStorage = offersStorage && !keyChanged,
            keyChanged = keyChanged,
            needsProgramUpdate = needsProgramUpdate,
        )
    }
}
