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
import com.sza.fastmediasorter.domain.model.LinkedComputerCardUi
import com.sza.fastmediasorter.domain.model.LinkedDeviceRowUi
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import com.sza.fastmediasorter.domain.model.MyDevicesLoadState
import com.sza.fastmediasorter.domain.model.MyDevicesPersonalUiState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onStart
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Locale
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
        revokedIdentities: Set<String> = emptySet(),
        unreachableIdentities: Set<String> = emptySet(),
        pendingIdentities: Set<String> = emptySet(),
        failedIdentities: Set<String> = emptySet(),
    ): MyDevicesPersonalUiState {
        val states = LinkedHashMap<String, CircleMembershipState>(entries.size)
        for (entry in entries) {
            val snapshot = directoriesByIdentity[entry.identity]
            if (entry.isLive && snapshot != null && entry.takesPartInCircle) {
                circleMembership.refreshDirectoryMembers(entry, snapshot.devices)
            }
            states[entry.deviceId] = circleStore.state(entry.deviceId)
        }
        return mapPersonalState(
            entries = entries,
            circleStatesByDeviceId = states,
            directoriesByIdentity = directoriesByIdentity,
            recentLog = recentLog,
            scopeProvider = { entry -> circleMembership.serverScope(entry) },
            revokedIdentities = revokedIdentities,
            unreachableIdentities = unreachableIdentities,
            pendingIdentities = pendingIdentities,
            failedIdentities = failedIdentities,
        )
    }

    /** One-act removal (P14): revokes the peer and rotates the circle secret (`epoch + 1`). */
    suspend fun removeLinkedDevice(
        entry: DeviceExchangeAccountEntry,
        row: LinkedDeviceRowUi,
        directory: MyDevicesDirectorySnapshot?,
    ): Boolean = removeLinkedDevice(entry, row.deviceId, directory?.devices.orEmpty())

    /** One-act removal by device ID (used by both row actions and confirmed notice removal). */
    suspend fun removeLinkedDevice(
        entry: DeviceExchangeAccountEntry,
        targetDeviceId: String,
        directoryDevices: List<SftpRendezvousDevice>,
    ): Boolean = try {
        circleMembership.removeMember(
            entry = entry,
            targetDeviceId = targetDeviceId,
            directory = directoryDevices,
            nowMs = System.currentTimeMillis(),
        )
        circleJoinNotifier.onDeviceRemovedFromNotice(entry.identity, targetDeviceId)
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
        private const val OLD_RECORD_DAYS = 7L
        private const val HOURS_PER_DAY = 24L
        private const val MINUTES_PER_HOUR = 60L
        private const val SECONDS_PER_MINUTE = 60L
        private const val MILLIS_PER_SECOND = 1_000L
        internal const val OLD_RECORD_AGE_MS =
            OLD_RECORD_DAYS * HOURS_PER_DAY * MINUTES_PER_HOUR * SECONDS_PER_MINUTE * MILLIS_PER_SECOND
        private val TRAILING_PROGRAM_SUFFIX = Regex("""^(.+?)\s*\([^()]+\)$""")

        /** Strips a trailing parenthesized program suffix like ` (FileDO)` or ` (FMS Viewer)`. */
        fun extractComputerName(deviceName: String): String {
            val trimmed = deviceName.trim()
            val base = TRAILING_PROGRAM_SUFFIX.matchEntire(trimmed)?.groupValues?.get(1)?.trim()
            return if (!base.isNullOrEmpty()) base else trimmed
        }

        /** Pure deterministic mapper for personal-mode computer cards, P22 notices, and T5 log slice. */
        @Suppress("LongParameterList")
        fun mapPersonalState(
            entries: List<DeviceExchangeAccountEntry>,
            circleStatesByDeviceId: Map<String, CircleMembershipState>,
            directoriesByIdentity: Map<String, MyDevicesDirectorySnapshot>,
            recentLog: List<RemoteCommandLogEntry>,
            scopeProvider: (DeviceExchangeAccountEntry) -> ByteArray,
            nowMs: Long = System.currentTimeMillis(),
            revokedIdentities: Set<String> = emptySet(),
            unreachableIdentities: Set<String> = emptySet(),
            pendingIdentities: Set<String> = emptySet(),
            failedIdentities: Set<String> = emptySet(),
        ): MyDevicesPersonalUiState {
            val liveMemberEntries = entries.filter { it.mayProduce && it.identity !in revokedIdentities }
            val hasLivePersonal = liveMemberEntries.any { entry ->
                circleStatesByDeviceId[entry.deviceId]?.mode == CircleMode.PERSONAL
            }
            val revokedPersonal = hasRevokedPersonal(entries, revokedIdentities, circleStatesByDeviceId)
            val isPersonal = hasLivePersonal || revokedPersonal
            val hasOnlineMember = liveMemberEntries.any {
                it.identity in directoriesByIdentity && it.identity !in unreachableIdentities
            }
            val inactiveIdentities = liveMemberEntries
                .filter { entry ->
                    entry.identity in unreachableIdentities ||
                        entry.isStaleServerAt(
                            nowMs = nowMs,
                            isOffline = entry.identity !in directoriesByIdentity,
                            hasAnotherOnlineServer = hasOnlineMember,
                        )
                }
                .mapTo(HashSet()) { it.identity }
            val serverUpdateNames = liveMemberEntries
                .filter { it.identity !in inactiveIdentities && it.circleServerNeedsUpdate }
                .map { it.serverLabel() }
            val serverNeedsUpdate = serverUpdateNames.isNotEmpty()
            val canUpgrade = !isPersonal && liveMemberEntries.any {
                it.identity !in inactiveIdentities && it.takesPartInCircle
            }

            val accumulator = collectEntriesAccumulator(
                liveMemberEntries,
                circleStatesByDeviceId,
                directoriesByIdentity,
                scopeProvider,
                revokedPersonal && !hasLivePersonal,
            )
            val isBehindCircle = (revokedPersonal && !hasLivePersonal) ||
                (accumulator.anyPersonalBehind && !accumulator.anyPersonalNotBehind)
            for (entry in entries) {
                val name = entry.deviceName?.trim()?.takeIf(String::isNotEmpty)
                if (name != null) {
                    accumulator.deviceNames.putIfAbsent(entry.deviceId, name)
                }
            }

            val (activeComputers, oldComputers) = groupAndOrderComputers(accumulator.linked, nowMs)
            val orderedLinked = (activeComputers + oldComputers)
                .flatMap { it.programs }
                .mapIndexed { idx, row -> row.copy(oneBasedIndex = idx + 1) }

            val loadState = resolveLoadState(
                memberEntries = liveMemberEntries,
                directoriesByIdentity = directoriesByIdentity,
                unreachableIdentities = unreachableIdentities,
                pendingIdentities = pendingIdentities,
                failedIdentities = failedIdentities,
                hasAnyItems = orderedLinked.isNotEmpty() || accumulator.legacy.isNotEmpty() || accumulator.droppedOut,
            )
            val cappedLog = recentLog.takeLast(RECENT_LOG_LIMIT).asReversed()
            return MyDevicesPersonalUiState(
                isPersonalMode = isPersonal,
                hasMemberAccount = liveMemberEntries.isNotEmpty(),
                linkedDevices = orderedLinked,
                linkedComputers = activeComputers,
                oldComputerRecords = oldComputers,
                legacyDevices = accumulator.legacy,
                showEmptyState = loadState == MyDevicesLoadState.READY && orderedLinked.isEmpty(),
                loadState = loadState,
                showUpgradeOffer = canUpgrade,
                showServerUpdateNotice = serverNeedsUpdate,
                serverUpdateNames = serverUpdateNames,
                showDroppedOutNotice = accumulator.droppedOut,
                isBehindCircle = isBehindCircle,
                recentRequests = cappedLog,
                deviceNamesById = accumulator.deviceNames,
            )
        }

        private fun hasRevokedPersonal(
            entries: List<DeviceExchangeAccountEntry>,
            revokedIdentities: Set<String>,
            circleStatesByDeviceId: Map<String, CircleMembershipState>,
        ): Boolean = entries.any { entry ->
            val state = circleStatesByDeviceId[entry.deviceId]
            (entry.revoked || entry.identity in revokedIdentities) &&
                state?.mode == CircleMode.PERSONAL &&
                state.identity != null
        }

        private fun resolveLoadState(
            memberEntries: List<DeviceExchangeAccountEntry>,
            directoriesByIdentity: Map<String, MyDevicesDirectorySnapshot>,
            unreachableIdentities: Set<String>,
            pendingIdentities: Set<String>,
            failedIdentities: Set<String>,
            hasAnyItems: Boolean,
        ): MyDevicesLoadState = when {
            hasAnyItems -> MyDevicesLoadState.READY
            memberEntries.any { it.identity in pendingIdentities } -> MyDevicesLoadState.LOADING
            memberEntries.any { it.identity in failedIdentities || it.identity in unreachableIdentities } &&
                memberEntries.none { it.identity in directoriesByIdentity } -> MyDevicesLoadState.ERROR
            else -> MyDevicesLoadState.READY
        }

        private class DirectoryAccumulator {
            val linked = mutableListOf<LinkedDeviceRowUi>()
            val legacy = mutableListOf<LinkedDeviceRowUi>()
            val seenLinkedKeys = LinkedHashSet<String>()
            val seenLegacyKeys = LinkedHashSet<String>()
            val deviceNames = LinkedHashMap<String, String>()
            var droppedOut = false
            var anyPersonalBehind = false
            var anyPersonalNotBehind = false
        }

        private fun collectEntriesAccumulator(
            liveMemberEntries: List<DeviceExchangeAccountEntry>,
            circleStatesByDeviceId: Map<String, CircleMembershipState>,
            directoriesByIdentity: Map<String, MyDevicesDirectorySnapshot>,
            scopeProvider: (DeviceExchangeAccountEntry) -> ByteArray,
            revokedOnlyPersonal: Boolean,
        ): DirectoryAccumulator {
            val acc = DirectoryAccumulator()
            if (revokedOnlyPersonal) {
                acc.droppedOut = true
                acc.anyPersonalBehind = true
            }
            for (entry in liveMemberEntries) {
                val state = circleStatesByDeviceId[entry.deviceId] ?: CircleMembershipState.strict()
                val directory = directoriesByIdentity[entry.identity] ?: continue
                collectEntryDevices(entry, directory, state, scopeProvider(entry), acc)
            }
            return acc
        }

        private fun collectEntryDevices(
            entry: DeviceExchangeAccountEntry,
            directory: MyDevicesDirectorySnapshot,
            state: CircleMembershipState,
            scope: ByteArray,
            acc: DirectoryAccumulator,
        ) {
            val coreDirectory = directory.devices.map(CircleMembershipManager::toCoreDeviceRecord)
            val verifiedById = if (state.mode == CircleMode.PERSONAL) {
                state.devices(coreDirectory, scope, entry.deviceId).associateBy { it.deviceId }
            } else {
                emptyMap()
            }
            if (state.mode == CircleMode.PERSONAL) {
                if (state.isBehind(coreDirectory, entry.deviceId, tokenRevoked = entry.revoked)) {
                    acc.anyPersonalBehind = true
                } else {
                    acc.anyPersonalNotBehind = true
                }
                if (state.needsRelink(coreDirectory, scope, entry.deviceId, tokenRevoked = entry.revoked)) {
                    acc.droppedOut = true
                }
            }

            for (device in directory.devices) {
                if (device.deviceName.isNotBlank()) {
                    acc.deviceNames[device.deviceId] = device.deviceName
                }
                if (device.deviceId == entry.deviceId) continue
                val key = "${entry.identity}|${device.deviceId}"
                val verified = verifiedById[device.deviceId]
                if (verified != null) {
                    if (acc.seenLinkedKeys.add(key)) {
                        val hasSplitCounts = directory.driveCountsByDeviceId.containsKey(device.deviceId) ||
                            directory.folderCountsByDeviceId.containsKey(device.deviceId)
                        val counts = if (hasSplitCounts) {
                            StorageCounts(
                                drives = directory.driveCountsByDeviceId[device.deviceId] ?: 0,
                                folders = directory.folderCountsByDeviceId[device.deviceId] ?: 0,
                            )
                        } else {
                            StorageCounts(drives = directory.resourceCountsByDeviceId[device.deviceId] ?: 0)
                        }
                        acc.linked += toRow(
                            oneBasedIndex = acc.linked.size + 1,
                            entryIdentity = entry.identity,
                            device = device,
                            offersStorage = offersStorage(device, directory.resourceDeviceIds),
                            counts = counts,
                            keyChanged = verified.keyChanged,
                            needsProgramUpdate = false,
                        )
                    }
                } else if (!device.supportsCircleV1 && acc.seenLegacyKeys.add(key)) {
                    acc.legacy += toRow(
                        oneBasedIndex = 0,
                        entryIdentity = entry.identity,
                        device = device,
                        offersStorage = false,
                        counts = StorageCounts(),
                        keyChanged = false,
                        needsProgramUpdate = true,
                    )
                }
            }
        }

        private fun groupAndOrderComputers(
            rows: List<LinkedDeviceRowUi>,
            nowMs: Long,
        ): Pair<List<LinkedComputerCardUi>, List<LinkedComputerCardUi>> {
            val grouped = rows.groupBy { row ->
                row.entryIdentity to extractComputerName(row.deviceName).lowercase(Locale.ROOT)
            }
            val cards = grouped.values.map { members -> buildComputerCard(members, nowMs) }
            val (oldRaw, activeRaw) = cards.partition { it.isOldRecord }

            val activeSorted = activeRaw.sortedWith(
                compareByDescending<LinkedComputerCardUi> { it.isOnline }
                    .thenByDescending { it.driveCount > 0 || it.folderCount > 0 || it.primaryStorageProgram != null }
                    .thenBy { it.computerName.lowercase(Locale.ROOT) }
                    .thenBy { it.entryIdentity },
            )
            val oldSorted = oldRaw.sortedWith(
                compareByDescending<LinkedComputerCardUi> { it.lastSeenMs ?: Long.MIN_VALUE }
                    .thenBy { it.computerName.lowercase(Locale.ROOT) }
                    .thenBy { it.entryIdentity },
            )

            val indexedActive = activeSorted.mapIndexed { idx, card -> card.copy(oneBasedIndex = idx + 1) }
            val offset = indexedActive.size
            val indexedOld = oldSorted.mapIndexed { idx, card -> card.copy(oneBasedIndex = offset + idx + 1) }
            return indexedActive to indexedOld
        }

        private fun buildComputerCard(
            members: List<LinkedDeviceRowUi>,
            nowMs: Long,
        ): LinkedComputerCardUi {
            val sortedPrograms = members.sortedWith(
                compareByDescending<LinkedDeviceRowUi> { it.isOnline }
                    .thenByDescending { it.offersStorage }
                    .thenByDescending { it.driveCount + it.folderCount }
                    .thenByDescending { it.supportsCommandV1 }
                    .thenBy { it.product.lowercase(Locale.ROOT) }
                    .thenBy { it.deviceName.lowercase(Locale.ROOT) },
            )
            val bareName = sortedPrograms.firstOrNull {
                it.deviceName.trim() == extractComputerName(it.deviceName)
            }?.deviceName?.trim()
            val computerName = bareName ?: extractComputerName(sortedPrograms.first().deviceName)
            val isOnline = sortedPrograms.any { it.isOnline }
            val lastSeenMs = sortedPrograms.mapNotNull { it.lastSeenMs }.maxOrNull()
            val isOldRecord = !isOnline && (lastSeenMs == null || (nowMs - lastSeenMs) > OLD_RECORD_AGE_MS)
            val primaryStorage = sortedPrograms.firstOrNull { it.offersStorage }
            val primaryControl = sortedPrograms.firstOrNull { !it.keyChanged && it.supportsCommandV1 }
                ?: sortedPrograms.firstOrNull { !it.keyChanged }

            return LinkedComputerCardUi(
                oneBasedIndex = 0,
                entryIdentity = sortedPrograms.first().entryIdentity,
                computerName = computerName,
                isOnline = isOnline,
                lastSeenMs = lastSeenMs,
                driveCount = sortedPrograms.sumOf { it.driveCount },
                primaryStorageProgram = primaryStorage,
                primaryControlProgram = primaryControl,
                hasKeyChanged = sortedPrograms.any { it.keyChanged },
                isOldRecord = isOldRecord,
                programs = sortedPrograms,
                folderCount = sortedPrograms.sumOf { it.folderCount },
            )
        }

        // A device enrolled with ROLE_RESOURCE_PRODUCER but publishing zero folders must not expose "Open files".
        private fun offersStorage(device: SftpRendezvousDevice, resourceDeviceIds: Set<String>): Boolean =
            device.deviceId in resourceDeviceIds

        private data class StorageCounts(
            val drives: Int = 0,
            val folders: Int = 0,
        )

        private fun toRow(
            oneBasedIndex: Int,
            entryIdentity: String,
            device: SftpRendezvousDevice,
            offersStorage: Boolean,
            counts: StorageCounts,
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
            driveCount = counts.drives,
            folderCount = counts.folders,
        )
    }
}
