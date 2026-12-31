package com.sza.fastmediasorter.ui.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import com.sza.fastmediasorter.domain.model.MyDevicesLoadState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.usecase.exchange.ManagePersonalDevicesUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyDevicesPersonalStateMapperTest {

    private val entry = DeviceExchangeAccountEntry(
        host = "exchange.example.test",
        port = 8443,
        login = "owner",
        deviceId = "self-device-id-0000001",
        pinnedCertificate = null,
        publicEndpoint = "exchange.example.test:8443",
        features = listOf(
            DeviceExchangeAccountEntry.FEATURE_SEALED,
            DeviceExchangeAccountEntry.FEATURE_CIRCLE,
            DeviceExchangeAccountEntry.FEATURE_COMMAND,
        ),
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    private val scopeBytes = CircleCrypto.serverScope("exchange.example.test:8443", "owner")

    @Test
    fun mapsVerifiedLinkedDevicesWithOneBasedIndexAndStorageGating() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val peer1Key = E2eDeviceKey.generate()
        val peer2Key = E2eDeviceKey.generate()

        val peer1 = device(
            id = "peer-device-id-0000001",
            name = "Work Laptop",
            key = peer1Key,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
                SftpRendezvousDevice.CAPABILITY_COMMAND_V1,
            ),
            circle = CircleCrypto.record(identity, scopeBytes, "peer-device-id-0000001", peer1Key.publicKey),
        )
        val peer2 = device(
            id = "peer-device-id-0000002",
            name = "Living Room TV",
            key = peer2Key,
            roles = listOf(SftpRendezvousDevice.ROLE_RECEIVER),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = CircleCrypto.record(identity, scopeBytes, "peer-device-id-0000002", peer2Key.publicKey),
        )
        val legacyPeer = device(
            id = "legacy-device-id-00001",
            name = "Old Tablet",
            key = E2eDeviceKey.generate(),
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1),
            circle = null,
        )

        val dir = MyDevicesDirectorySnapshot(
            devices = listOf(peer1, peer2, legacyPeer),
            resourceDeviceIds = setOf(peer1.deviceId),
            resourceCountsByDeviceId = mapOf(peer1.deviceId to 1),
        )
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(entry.identity to dir),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertTrue(ui.isPersonalMode)
        assertFalse(ui.showEmptyState)
        assertFalse(ui.showUpgradeOffer)
        assertFalse(ui.showServerUpdateNotice)
        assertEquals(2, ui.linkedDevices.size)
        assertEquals(1, ui.linkedDevices[0].oneBasedIndex)
        assertEquals("Work Laptop", ui.linkedDevices[0].deviceName)
        assertTrue(ui.linkedDevices[0].offersStorage)
        assertEquals(2, ui.linkedDevices[1].oneBasedIndex)
        assertEquals("Living Room TV", ui.linkedDevices[1].deviceName)
        assertFalse(ui.linkedDevices[1].offersStorage)

        assertEquals(2, ui.linkedComputers.size)
        assertEquals("Work Laptop", ui.linkedComputers[0].computerName)
        assertEquals("Living Room TV", ui.linkedComputers[1].computerName)

        assertEquals(1, ui.legacyDevices.size)
        assertTrue(ui.legacyDevices[0].needsProgramUpdate)
        assertFalse(ui.legacyDevices[0].offersStorage)
    }

    @Test
    fun groupsFourProgramsOfOneComputerIntoSingleCardWithDriveCountAndStoragePrimary() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val fmsKey = E2eDeviceKey.generate()
        val filedoKey = E2eDeviceKey.generate()
        val cyrflipKey = E2eDeviceKey.generate()
        val streamsKey = E2eDeviceKey.generate()

        val fmsViewer = device(
            id = "szamedia-fms-viewer-01",
            name = "SZAMEDIA (FMS Viewer)",
            key = fmsKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_CONSUMER),
            capabilities = fullCircleCapabilities(),
            circle = CircleCrypto.record(identity, scopeBytes, "szamedia-fms-viewer-01", fmsKey.publicKey),
        ).copy(
            product = "fms-windows",
            presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
            lastSeenMs = BASE_NOW_MS - ONE_HOUR_MS,
            updatedAtMs = BASE_NOW_MS - ONE_HOUR_MS,
        )
        val filedo = device(
            id = "szamedia-filedo-000002",
            name = "SZAMEDIA (FileDO)",
            key = filedoKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = fullCircleCapabilities(),
            circle = CircleCrypto.record(identity, scopeBytes, "szamedia-filedo-000002", filedoKey.publicKey),
        ).copy(product = "filedo-windows")
        val cyrflip = device(
            id = "szamedia-cyrflip-00003",
            name = "SZAMEDIA",
            key = cyrflipKey,
            roles = emptyList(),
            capabilities = fullCircleCapabilities(),
            circle = CircleCrypto.record(identity, scopeBytes, "szamedia-cyrflip-00003", cyrflipKey.publicKey),
        ).copy(product = "cyrflip-windows")
        val streams = device(
            id = "szamedia-streams-00004",
            name = "SZAMEDIA (StreamsPlayer)",
            key = streamsKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RECEIVER),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = CircleCrypto.record(identity, scopeBytes, "szamedia-streams-00004", streamsKey.publicKey),
        ).copy(
            product = "streamsplayer-windows",
            presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
            lastSeenMs = BASE_NOW_MS - TWO_HOURS_MS,
            updatedAtMs = BASE_NOW_MS - TWO_HOURS_MS,
        )

        val dir = MyDevicesDirectorySnapshot(
            devices = listOf(fmsViewer, filedo, cyrflip, streams),
            resourceDeviceIds = setOf(filedo.deviceId),
            resourceCountsByDeviceId = mapOf(filedo.deviceId to FIVE_DRIVES),
        )
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(entry.identity to dir),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertEquals(1, ui.linkedComputers.size)
        val card = ui.linkedComputers.single()
        assertEquals(1, card.oneBasedIndex)
        assertEquals("SZAMEDIA", card.computerName)
        assertTrue(card.isOnline)
        assertEquals(FIVE_DRIVES, card.driveCount)
        assertEquals(4, card.programs.size)
        assertNotNull(card.primaryStorageProgram)
        assertEquals(filedo.deviceId, card.primaryStorageProgram?.deviceId)
        assertEquals(filedo.deviceId, card.programs.first().deviceId)
        assertTrue(ui.oldComputerRecords.isEmpty())
    }

    @Test
    fun ordersOnlineComputersFirstRecentOfflineBelowAndFoldsOldOfflineRecords() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val oldKey = E2eDeviceKey.generate()
        val recentOfflineKey = E2eDeviceKey.generate()
        val onlineNoDrivesKey = E2eDeviceKey.generate()
        val onlineDrivesKey = E2eDeviceKey.generate()

        val oldPc = device(
            id = "old-pc-000000000000001",
            name = "ANCIENT (FileDO)",
            key = oldKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = fullCircleCapabilities(),
            circle = CircleCrypto.record(identity, scopeBytes, "old-pc-000000000000001", oldKey.publicKey),
        ).copy(
            presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
            lastSeenMs = BASE_NOW_MS - TEN_DAYS_MS,
            updatedAtMs = BASE_NOW_MS - TEN_DAYS_MS,
        )
        val recentOffline = device(
            id = "hw11-00000000000000002",
            name = "HW11 (FileDO)",
            key = recentOfflineKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = fullCircleCapabilities(),
            circle = CircleCrypto.record(identity, scopeBytes, "hw11-00000000000000002", recentOfflineKey.publicKey),
        ).copy(
            presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
            lastSeenMs = BASE_NOW_MS - ONE_HOUR_MS,
            updatedAtMs = BASE_NOW_MS - ONE_HOUR_MS,
        )
        val onlineNoDrives = device(
            id = "mark-00000000000000003",
            name = "MARK",
            key = onlineNoDrivesKey,
            roles = emptyList(),
            capabilities = fullCircleCapabilities(),
            circle = CircleCrypto.record(identity, scopeBytes, "mark-00000000000000003", onlineNoDrivesKey.publicKey),
        )
        val onlineWithDrives = device(
            id = "szamedia-0000000000004",
            name = "SZAMEDIA (FileDO)",
            key = onlineDrivesKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = fullCircleCapabilities(),
            circle = CircleCrypto.record(identity, scopeBytes, "szamedia-0000000000004", onlineDrivesKey.publicKey),
        )

        val dir = MyDevicesDirectorySnapshot(
            devices = listOf(oldPc, recentOffline, onlineNoDrives, onlineWithDrives),
            resourceDeviceIds = setOf(onlineWithDrives.deviceId),
            resourceCountsByDeviceId = mapOf(onlineWithDrives.deviceId to FIVE_DRIVES),
        )
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(entry.identity to dir),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertEquals(listOf("SZAMEDIA", "MARK", "HW11"), ui.linkedComputers.map { it.computerName })
        assertTrue(ui.linkedComputers[0].isOnline)
        assertTrue(ui.linkedComputers[1].isOnline)
        assertFalse(ui.linkedComputers[2].isOnline)
        assertEquals(listOf("ANCIENT"), ui.oldComputerRecords.map { it.computerName })
        assertTrue(ui.oldComputerRecords.single().isOldRecord)
    }

    @Test
    fun resourceRecordMarksPeerAsOfferingStorageEvenWithoutProducerRole() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val peerKey = E2eDeviceKey.generate()
        val peer = device(
            id = "peer-device-id-0000003",
            name = "Media PC",
            key = peerKey,
            roles = emptyList(),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = CircleCrypto.record(identity, scopeBytes, "peer-device-id-0000003", peerKey.publicKey),
        )
        val dir = MyDevicesDirectorySnapshot(listOf(peer), setOf(peer.deviceId))
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(entry.identity to dir),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertEquals(1, ui.linkedDevices.size)
        assertTrue(ui.linkedDevices.first().offersStorage)
    }

    @Test
    fun strictAccountShowsUpgradeOfferAndEmptyState() {
        val strictState = CircleMembershipState.strict()
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to strictState),
            directoriesByIdentity = emptyMap(),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertFalse(ui.isPersonalMode)
        assertTrue(ui.showUpgradeOffer)
        assertTrue(ui.showEmptyState)
        assertFalse(ui.showServerUpdateNotice)
    }

    @Test
    fun serverWithoutCircleFeatureShowsServerUpdateNoticeAndNoUpgradeOffer() {
        val oldServerEntry = entry.copy(features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED))
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(oldServerEntry),
            circleStatesByDeviceId = mapOf(oldServerEntry.deviceId to CircleMembershipState.strict()),
            directoriesByIdentity = emptyMap(),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertTrue(ui.showServerUpdateNotice)
        assertFalse(ui.showUpgradeOffer)
    }

    @Test
    fun recentRequestsKeepsLatestTwentyNewestFirst() {
        val log = (1..25).map { idx ->
            RemoteCommandLogEntry(
                timeMillis = idx * 1_000L,
                controllerName = "Laptop",
                deviceId = "peer-1",
                verified = true,
                verb = "status",
                riskClass = null,
                status = RemoteCommandAnswer.STATUS_DONE,
                reason = null,
            )
        }
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to CircleMembershipState.strict()),
            directoriesByIdentity = emptyMap(),
            recentLog = log,
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertEquals(20, ui.recentRequests.size)
        assertEquals(25_000L, ui.recentRequests.first().timeMillis)
        assertEquals(6_000L, ui.recentRequests.last().timeMillis)
        assertEquals(CircleMode.STRICT, CircleMembershipState.strict().mode)
    }

    @Test
    fun droppedOutDetectedWhenPeerMovedToHigherEpochEvenWithStaleLinkedPeer() {
        val state = CircleMembershipState.bootstrap()
        val epoch1 = state.identity!!
        val epoch2 = CircleIdentity(
            circleId = epoch1.circleId,
            secret = E2eRandom.secure.next(CircleCrypto.SECRET_LENGTH),
            epoch = EPOCH_TWO,
        )
        val stalePeerKey = E2eDeviceKey.generate()
        val rotatedPeerKey = E2eDeviceKey.generate()

        val staleOfflinePeer = device(
            id = "stale-peer-0000001",
            name = "HW11 (FileDO)",
            key = stalePeerKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = CircleCrypto.record(epoch1, scopeBytes, "stale-peer-0000001", stalePeerKey.publicKey),
        )
        val rotatedPeer = device(
            id = "rotated-peer-00001",
            name = "W25",
            key = rotatedPeerKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = CircleCrypto.record(epoch2, scopeBytes, "rotated-peer-00001", rotatedPeerKey.publicKey),
        )

        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(
                entry.identity to MyDevicesDirectorySnapshot(
                    devices = listOf(staleOfflinePeer, rotatedPeer),
                    resourceDeviceIds = emptySet(),
                ),
            ),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertTrue(ui.isPersonalMode)
        assertEquals(1, ui.linkedDevices.size)
        assertTrue(ui.showDroppedOutNotice)
    }

    @Test
    fun droppedOutDetectedWhenOnlyUnverifiedCirclePeersExist() {
        val state = CircleMembershipState.bootstrap()
        val foreignIdentity = CircleMembershipState.bootstrap().identity!!
        val peerKey = E2eDeviceKey.generate()
        val peer = device(
            id = "foreign-peer-00001",
            name = "SZAMEDIA",
            key = peerKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = CircleCrypto.record(foreignIdentity, scopeBytes, "foreign-peer-00001", peerKey.publicKey),
        )

        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(
                entry.identity to MyDevicesDirectorySnapshot(listOf(peer), emptySet()),
            ),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertTrue(ui.linkedDevices.isEmpty())
        assertTrue(ui.showDroppedOutNotice)
    }

    @Test
    fun droppedOutDetectedWhenPersonalEntryIsRevoked() {
        val state = CircleMembershipState.bootstrap()
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = emptyMap(),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
            revokedIdentities = setOf(entry.identity),
        )

        assertTrue(ui.isPersonalMode)
        assertTrue(ui.showDroppedOutNotice)
    }

    @Test
    fun deadFirstOldServerDoesNotTriggerUpdateNoticeWhenLiveSecondServerSupportsCircle() {
        val deadFirst = entry.copy(
            host = "dead.example.test",
            deviceId = "dead-device-id-0000001",
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED),
            lastAnsweredAtMs = BASE_NOW_MS - TEN_DAYS_MS,
        )
        val liveSecond = entry.copy(
            host = "live.example.test",
            deviceId = "live-device-id-0000002",
            lastAnsweredAtMs = BASE_NOW_MS,
        )
        val liveState = CircleMembershipState.bootstrap()
        val identity = liveState.identity!!
        val peerKey = E2eDeviceKey.generate()
        val peer = device(
            id = "live-peer-000000000001",
            name = "W25",
            key = peerKey,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = fullCircleCapabilities(),
            circle = CircleCrypto.record(identity, scopeBytes, "live-peer-000000000001", peerKey.publicKey),
        )

        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(deadFirst, liveSecond),
            circleStatesByDeviceId = mapOf(
                deadFirst.deviceId to CircleMembershipState.strict(),
                liveSecond.deviceId to liveState,
            ),
            directoriesByIdentity = mapOf(
                liveSecond.identity to MyDevicesDirectorySnapshot(listOf(peer), emptySet()),
            ),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
            unreachableIdentities = setOf(deadFirst.identity),
        )

        assertTrue(ui.isPersonalMode)
        assertFalse(ui.showServerUpdateNotice)
        assertTrue(ui.serverUpdateNames.isEmpty())
        assertEquals(listOf("W25"), ui.linkedComputers.map { it.computerName })
    }

    @Test
    fun reachableOldFirstServerNamesItselfInUpdateNoticeAlongsideLiveSecondServer() {
        val oldFirst = entry.copy(
            host = "old.example.test",
            deviceId = "old-device-id-00000001",
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED),
            lastAnsweredAtMs = BASE_NOW_MS,
        )
        val liveSecond = entry.copy(
            host = "live.example.test",
            deviceId = "live-device-id-0000002",
            lastAnsweredAtMs = BASE_NOW_MS,
        )

        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(oldFirst, liveSecond),
            circleStatesByDeviceId = mapOf(
                oldFirst.deviceId to CircleMembershipState.strict(),
                liveSecond.deviceId to CircleMembershipState.bootstrap(),
            ),
            directoriesByIdentity = mapOf(
                oldFirst.identity to MyDevicesDirectorySnapshot(emptyList(), emptySet()),
                liveSecond.identity to MyDevicesDirectorySnapshot(emptyList(), emptySet()),
            ),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertTrue(ui.showServerUpdateNotice)
        assertEquals(listOf(oldFirst.serverLabel()), ui.serverUpdateNames)
    }

    @Test
    fun pendingMemberEntryShowsLoadingAndHidesEmptyState() {
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to CircleMembershipState.bootstrap()),
            directoriesByIdentity = emptyMap(),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
            pendingIdentities = setOf(entry.identity),
        )

        assertEquals(MyDevicesLoadState.LOADING, ui.loadState)
        assertFalse(ui.showEmptyState)
    }

    @Test
    fun failedMemberEntryWithNoDirectoryShowsErrorAndHidesEmptyState() {
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to CircleMembershipState.bootstrap()),
            directoriesByIdentity = emptyMap(),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
            failedIdentities = setOf(entry.identity),
        )

        assertEquals(MyDevicesLoadState.ERROR, ui.loadState)
        assertFalse(ui.showEmptyState)
    }

    @Test
    fun answeredEmptyDirectoryShowsReadyAndEmptyState() {
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to CircleMembershipState.bootstrap()),
            directoriesByIdentity = mapOf(entry.identity to MyDevicesDirectorySnapshot(emptyList(), emptySet())),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertEquals(MyDevicesLoadState.READY, ui.loadState)
        assertTrue(ui.showEmptyState)
    }

    @Test
    fun deviceNamesByIdIgnoresBlankDirectoryNamesAndSeedsOwnEntryName() {
        val state = CircleMembershipState.bootstrap()
        val namedEntry = entry.copy(deviceName = "My Phone")
        val blankPeer = device(
            id = "peer-blank-name-0001",
            name = "   ",
            key = E2eDeviceKey.generate(),
            roles = emptyList(),
            capabilities = fullCircleCapabilities(),
            circle = null,
        )
        val namedPeer = device(
            id = "peer-named-000000001",
            name = "SZAMEDIA",
            key = E2eDeviceKey.generate(),
            roles = emptyList(),
            capabilities = fullCircleCapabilities(),
            circle = null,
        )

        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(namedEntry),
            circleStatesByDeviceId = mapOf(namedEntry.deviceId to state),
            directoriesByIdentity = mapOf(
                namedEntry.identity to MyDevicesDirectorySnapshot(listOf(blankPeer, namedPeer), emptySet()),
            ),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertFalse(blankPeer.deviceId in ui.deviceNamesById)
        assertEquals("SZAMEDIA", ui.deviceNamesById[namedPeer.deviceId])
        assertEquals("My Phone", ui.deviceNamesById[namedEntry.deviceId])
    }

    private fun fullCircleCapabilities(): List<String> = listOf(
        SftpRendezvousDevice.CAPABILITY_E2E_V1,
        SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
        SftpRendezvousDevice.CAPABILITY_COMMAND_V1,
    )

    private fun device(
        id: String,
        name: String,
        key: E2eDeviceKey,
        roles: List<String>,
        capabilities: List<String>,
        circle: com.sza.core.exchange.directory.DeviceExchangeCircleRecord?,
    ) = SftpRendezvousDevice(
        deviceId = id,
        deviceName = name,
        product = "fms-windows",
        productVersion = "1.0",
        platform = "windows",
        roles = roles,
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = BASE_NOW_MS,
        writtenAtMs = BASE_NOW_MS,
        ttlSeconds = 600L,
        capabilities = capabilities,
        e2eKem = key.kem,
        lastSeenMs = BASE_NOW_MS,
        circle = circle,
    )

    private companion object {
        const val BASE_NOW_MS = 1_760_000_000_000L
        const val ONE_HOUR_MS = 3_600_000L
        const val TWO_HOURS_MS = 7_200_000L
        const val TEN_DAYS_MS = 10L * 24L * 3_600_000L
        const val FIVE_DRIVES = 5
        const val EPOCH_TWO = 2L
    }
}
