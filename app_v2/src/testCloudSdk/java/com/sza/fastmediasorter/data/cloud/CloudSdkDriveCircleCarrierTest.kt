package com.sza.fastmediasorter.data.cloud

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleJoinVerdict
import com.sza.core.exchange.circle.CircleLink
import com.sza.core.exchange.circle.CircleLinkInviter
import com.sza.core.exchange.circle.CircleLinkJoiner
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleStep
import com.sza.core.exchange.directory.DeviceExchangeDeviceRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketEntry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketExpiry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketManifest
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePayloadKind
import com.sza.fastmediasorter.domain.model.transfer.CrossDeviceQueueSnapshot
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandParty
import com.sza.fastmediasorter.domain.model.transfer.DriveQuota
import com.sza.fastmediasorter.domain.model.transfer.OutgoingPacketFile
import com.sza.fastmediasorter.domain.transfer.CrossDeviceTransferRepository
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.util.concurrent.TimeUnit
import com.sza.core.exchange.e2e.E2eDeviceKey as CoreE2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey as LegacyE2eDeviceKey

/**
 * Unit tests for [CloudSdkDriveCircleCarrier] (`SRC_CLOUD_SDK` source set).
 * Verifies `scopeBytes = "drive"` tags, HPKE Auth join box opening, secret rotation adoption/rejection,
 * bidirectional cross-carrier replay rejection, box size bounds, and item X clear-access isolation.
 */
class CloudSdkDriveCircleCarrierTest {

    private val inviterLegacyKey = LegacyE2eDeviceKey.generate()
    private val joinerLegacyKey = LegacyE2eDeviceKey.generate()
    private val outsiderLegacyKey = LegacyE2eDeviceKey.generate()

    private val inviterSelf = E2eSelf(INVITER_ID, toCore(inviterLegacyKey))
    private val joinerSelf = E2eSelf(JOINER_ID, toCore(joinerLegacyKey))
    private val outsiderSelf = E2eSelf(OUTSIDER_ID, toCore(outsiderLegacyKey))

    private val circleId = E2eBytes.b64url(E2eRandom.secure.next(CircleCrypto.CIRCLE_ID_LENGTH))
    private val epoch1Identity = CircleIdentity(circleId, E2eRandom.secure.next(CircleCrypto.SECRET_LENGTH), 1L)
    private val serverScope = CircleCrypto.serverScope("exchange.example.test:8443", "alice")
    private val driveScope = CircleCrypto.driveScope()

    @Test
    fun `isAvailable is true and buildSelfCircleRecord uses drive scope only`() = runTest {
        val circleStore = InMemoryCircleStore()
        val keyStore = StaticKeyStore(mapOf(INVITER_ID to inviterLegacyKey))
        val carrier = CloudSdkDriveCircleCarrier(FakeTransferRepo(), circleStore, keyStore)

        assertTrue(carrier.isAvailable)
        assertNull(carrier.buildSelfCircleRecord(INVITER_ID))

        circleStore.save(INVITER_ID, CircleMembershipState.strict().link(epoch1Identity, emptyMap()))
        val record = checkNotNull(carrier.buildSelfCircleRecord(INVITER_ID))
        assertTrue(
            CircleCrypto.isMember(
                epoch1Identity,
                driveScope,
                INVITER_ID,
                inviterSelf.key.kem,
                CIRCLE_CAPABILITIES,
                record,
            ),
        )
        assertFalse(
            CircleCrypto.isMember(
                epoch1Identity,
                serverScope,
                INVITER_ID,
                inviterSelf.key.kem,
                CIRCLE_CAPABILITIES,
                record,
            ),
        )
        assertNull(carrier.buildSelfCircleRecord(OUTSIDER_ID))
    }

    @Test
    fun `verifyDeviceRecord accepts Drive tag and rejects cross-carrier server tag replay`() = runTest {
        val carrier = CloudSdkDriveCircleCarrier(
            FakeTransferRepo(),
            InMemoryCircleStore(),
            StaticKeyStore(emptyMap()),
        )
        val state = CircleMembershipState.strict().link(epoch1Identity, emptyMap())
        val driveRecord = CircleCrypto.record(epoch1Identity, driveScope, JOINER_ID, joinerSelf.key.publicKey)
        val serverRecord = CircleCrypto.record(epoch1Identity, serverScope, JOINER_ID, joinerSelf.key.publicKey)

        val drivePeer = deviceOf(JOINER_ID, joinerSelf.key.kem, driveRecord)
        val replayedServerPeer = deviceOf(JOINER_ID, joinerSelf.key.kem, serverRecord)

        assertTrue(carrier.verifyDeviceRecord(state, drivePeer))
        assertFalse(carrier.verifyDeviceRecord(state, replayedServerPeer))
        assertFalse(
            CircleCrypto.isMember(
                epoch1Identity,
                serverScope,
                JOINER_ID,
                joinerSelf.key.kem,
                CIRCLE_CAPABILITIES,
                driveRecord,
            ),
        )
        assertFalse(carrier.verifyDeviceRecord(CircleMembershipState.strict(), drivePeer))
    }

    @Test
    fun `publish helpers emit v2 payload-less manifests with exact TTLs and enforce bounds`() = runTest {
        val repo = FakeTransferRepo()
        val carrier = CloudSdkDriveCircleCarrier(repo, InMemoryCircleStore(), StaticKeyStore(emptyMap()))
        val sender = DriveCommandParty(INVITER_ID, "PC")
        val target = DriveCommandParty(JOINER_ID, "Phone")

        val req = carrier.publishJoinRequest("jr1", sender, target, "lid1", "prf1", NOW_MS).getOrThrow()
        assertEquals(CrossDevicePayloadKind.CIRCLE_JOIN_REQUEST, req.payloadKind)
        assertEquals(CrossDevicePacketExpiry.CIRCLE_JOIN_REQUEST_TTL_SECONDS, req.ttlSeconds)
        assertEquals(CrossDevicePacketManifest.SCHEMA_V2, req.schemaVersion)
        assertTrue(req.fileNames.isEmpty())

        val joinBox = carrier.publishJoinBox("jb1", sender, target, "lid1", SAMPLE_BOX, NOW_MS).getOrThrow()
        assertEquals(CrossDevicePayloadKind.CIRCLE_JOIN_BOX, joinBox.payloadKind)
        assertEquals(CrossDevicePacketExpiry.CIRCLE_JOIN_BOX_TTL_SECONDS, joinBox.ttlSeconds)

        val secretBox = carrier.publishSecretBox("sb1", sender, target, "2", 2L, SAMPLE_BOX, NOW_MS).getOrThrow()
        assertEquals(CrossDevicePayloadKind.CIRCLE_SECRET_BOX, secretBox.payloadKind)
        assertEquals(CrossDevicePacketExpiry.CIRCLE_SECRET_BOX_TTL_SECONDS, secretBox.ttlSeconds)
        assertEquals(2L, secretBox.epoch)

        val oversized = "{\"ct\":\"${"x".repeat(DeviceExchangeFrameCodec.MAX_CIRCLE_BOX_BYTES)}\"}"
        assertTrue(carrier.publishJoinBox("jb2", sender, target, "lid1", oversized, NOW_MS).isFailure)
        assertTrue(carrier.publishSecretBox("sb2", sender, target, "0", 0L, SAMPLE_BOX, NOW_MS).isFailure)
        // Item X guard: carrier only writes payload-less manifests, never clear access resources or files.
        assertTrue(repo.uploadedFileCounts.all { it == 0 })
    }

    @Test
    fun `listCirclePackets groups circle kinds and filters expired entries on Drive clock`() = runTest {
        val repo = FakeTransferRepo()
        val carrier = CloudSdkDriveCircleCarrier(repo, InMemoryCircleStore(), StaticKeyStore(emptyMap()))
        val sender = DriveCommandParty(INVITER_ID, "PC")
        val target = DriveCommandParty(JOINER_ID, "Phone")

        val freshReq = carrier.publishJoinRequest("jr_fresh", sender, target, "lid", "prf", 0L).getOrThrow()
        val expiredBox = carrier.publishJoinBox("jb_old", sender, target, "lid", SAMPLE_BOX, 0L).getOrThrow()
        val freshSecret = carrier.publishSecretBox("sb_fresh", sender, target, "2", 2L, SAMPLE_BOX, 0L).getOrThrow()

        repo.serverNowMs = NOW_MS
        repo.entries += listOf(
            CrossDevicePacketEntry(freshReq, "f1", NOW_MS - TimeUnit.SECONDS.toMillis(FRESH_AGE_SECONDS)),
            CrossDevicePacketEntry(expiredBox, "f2", NOW_MS - TimeUnit.SECONDS.toMillis(EXPIRED_JOIN_AGE_SECONDS)),
            CrossDevicePacketEntry(freshSecret, "f3", NOW_MS - TimeUnit.DAYS.toMillis(ONE_DAY)),
        )

        val batch = carrier.listCirclePackets().getOrThrow()
        assertEquals(listOf("jr_fresh"), batch.joinRequests.map { it.packetId })
        assertTrue(batch.joinBoxes.isEmpty())
        assertEquals(listOf("sb_fresh"), batch.secretBoxes.map { it.packetId })
        assertEquals(NOW_MS, batch.serverNowMs)
    }

    @Test
    fun `openJoinBox opens Drive HPKE Auth box and rejects server-scoped proof or wrong inviter key`() = runTest {
        val repo = FakeTransferRepo()
        val keyStore = StaticKeyStore(mapOf(JOINER_ID to joinerLegacyKey))
        val carrier = CloudSdkDriveCircleCarrier(repo, InMemoryCircleStore(), keyStore)
        val link = driveLink(inviterSelf)

        val driveProof = CircleLinkJoiner.request(link, driveScope, joinerSelf).members.get("proof").asString
        val inviterRegistry = CircleLinkInviter({ 0L })
        inviterRegistry.register(link, LINK_TTL_MS)
        val accepted = inviterRegistry.handle(
            link.linkId,
            driveProof,
            joinerSelf.deviceId,
            joinerSelf.key.kem,
            CIRCLE_CAPABILITIES,
            epoch1Identity,
            driveScope,
            inviterSelf,
            0L,
        ) as CircleJoinVerdict.Accepted
        val manifest = carrier.publishJoinBox(
            "jb_ok",
            DriveCommandParty(INVITER_ID, "PC"),
            DriveCommandParty(JOINER_ID, "Phone"),
            link.linkId,
            accepted.box.toString(),
            NOW_MS,
        ).getOrThrow()

        val opened = carrier.openJoinBox(link, CrossDevicePacketEntry(manifest, "folder_ok", NOW_MS), JOINER_ID, NOW_MS)
            .getOrThrow()
        assertArrayEquals(epoch1Identity.secret, opened.identity.secret)
        assertEquals(inviterSelf.key.kem, opened.senderKem)

        // Wrong inviter key pin (server MITM key swap) is rejected.
        val wrongPinLink = driveLink(outsiderSelf).copy(
            linkId = link.linkId,
            linkSecret = link.linkSecret,
            inviterDeviceId = INVITER_ID,
        )
        assertTrue(
            carrier.openJoinBox(wrongPinLink, CrossDevicePacketEntry(manifest, "folder_ok", NOW_MS), JOINER_ID, NOW_MS)
                .isFailure,
        )

        // Server-scoped join box is rejected on Drive.
        val serverProof = CircleLinkJoiner.request(link, serverScope, joinerSelf).members.get("proof").asString
        val serverRegistry = CircleLinkInviter({ 0L })
        serverRegistry.register(link, LINK_TTL_MS)
        val serverAccepted = serverRegistry.handle(
            link.linkId,
            serverProof,
            joinerSelf.deviceId,
            joinerSelf.key.kem,
            CIRCLE_CAPABILITIES,
            epoch1Identity,
            serverScope,
            inviterSelf,
            0L,
        ) as CircleJoinVerdict.Accepted
        val serverManifest = carrier.publishJoinBox(
            "jb_srv",
            DriveCommandParty(INVITER_ID, "PC"),
            DriveCommandParty(JOINER_ID, "Phone"),
            link.linkId,
            serverAccepted.box.toString(),
            NOW_MS,
        ).getOrThrow()
        assertTrue(
            carrier.openJoinBox(link, CrossDevicePacketEntry(serverManifest, "folder_srv", NOW_MS), JOINER_ID, NOW_MS)
                .isFailure,
        )
    }

    @Test
    fun `processSecretBoxes adopts valid rotation, deletes packet, and rejects forged sender`() = runTest {
        val repo = FakeTransferRepo()
        val circleStore = InMemoryCircleStore()
        val keyStore = StaticKeyStore(mapOf(JOINER_ID to joinerLegacyKey, OUTSIDER_ID to outsiderLegacyKey))
        val carrier = CloudSdkDriveCircleCarrier(repo, circleStore, keyStore)

        val joinerState = CircleMembershipState.strict().link(
            epoch1Identity,
            mapOf(INVITER_ID to inviterSelf.key.kem, OUTSIDER_ID to outsiderSelf.key.kem),
        )
        circleStore.save(JOINER_ID, joinerState)

        val inviterState = CircleMembershipState.strict().link(
            epoch1Identity,
            mapOf(JOINER_ID to joinerSelf.key.kem, OUTSIDER_ID to outsiderSelf.key.kem),
        )
        val directory = listOf(
            coreRecord(INVITER_ID, inviterSelf.key.kem, epoch1Identity),
            coreRecord(JOINER_ID, joinerSelf.key.kem, epoch1Identity),
            coreRecord(OUTSIDER_ID, outsiderSelf.key.kem, epoch1Identity),
        )
        val validManifest = publishRotationBox(
            carrier,
            RotationBoxSpec(
                state = inviterState,
                targetDeviceId = OUTSIDER_ID,
                directory = directory,
                sender = inviterSelf,
                packetId = "sb_rot2",
                epoch = EPOCH_TWO,
            ),
        )

        // Outsider tries to forge an epoch 3 rotation after being removed; must be rejected.
        val forgedState = CircleMembershipState.strict().link(
            CircleIdentity(circleId, E2eRandom.secure.next(CircleCrypto.SECRET_LENGTH), EPOCH_TWO),
            mapOf(JOINER_ID to joinerSelf.key.kem),
        )
        val forgedManifest = publishRotationBox(
            carrier,
            RotationBoxSpec(
                state = forgedState,
                targetDeviceId = INVITER_ID,
                directory = listOf(
                    coreRecord(JOINER_ID, joinerSelf.key.kem, forgedState.identity!!),
                    coreRecord(OUTSIDER_ID, outsiderSelf.key.kem, forgedState.identity!!),
                ),
                sender = outsiderSelf,
                packetId = "sb_forged3",
                epoch = EPOCH_THREE,
                senderName = "Rogue",
            ),
        )

        val outcome = carrier.processSecretBoxes(
            JOINER_ID,
            listOf(
                CrossDevicePacketEntry(validManifest, "f_rot2", NOW_MS),
                CrossDevicePacketEntry(forgedManifest, "f_forged3", NOW_MS),
            ),
            NOW_MS,
        ).getOrThrow()

        assertEquals(1, outcome.adoptedCount)
        assertEquals(1, outcome.rejectedCount)
        assertEquals(EPOCH_TWO, outcome.state.identity?.epoch)
        assertTrue(OUTSIDER_ID in outcome.state.removedDeviceIds)
        assertEquals(listOf("sb_rot2"), outcome.deletedPacketIds)
        assertNotNull(circleStore.existing(JOINER_ID))
    }

    @Test
    fun `processSecretBoxes refreshes Drive directory members and adopts rotation in one call`() = runTest {
        val repo = FakeTransferRepo()
        val circleStore = InMemoryCircleStore()
        val keyStore = StaticKeyStore(mapOf(JOINER_ID to joinerLegacyKey))
        val carrier = CloudSdkDriveCircleCarrier(repo, circleStore, keyStore)

        // Joiner starts with empty trusted set; inviter is only present in Drive directory snapshot.
        circleStore.save(JOINER_ID, CircleMembershipState.strict().link(epoch1Identity, emptyMap()))

        val inviterState = CircleMembershipState.strict().link(
            epoch1Identity,
            mapOf(JOINER_ID to joinerSelf.key.kem, OUTSIDER_ID to outsiderSelf.key.kem),
        )
        val coreDirectory = listOf(
            coreRecord(INVITER_ID, inviterSelf.key.kem, epoch1Identity),
            coreRecord(JOINER_ID, joinerSelf.key.kem, epoch1Identity),
            coreRecord(OUTSIDER_ID, outsiderSelf.key.kem, epoch1Identity),
        )
        val validManifest = publishRotationBox(
            carrier,
            RotationBoxSpec(
                state = inviterState,
                targetDeviceId = OUTSIDER_ID,
                directory = coreDirectory,
                sender = inviterSelf,
                packetId = "sb_drive_refresh_2",
                epoch = EPOCH_TWO,
            ),
        )
        val driveDirectory = listOf(
            deviceOf(
                INVITER_ID,
                inviterSelf.key.kem,
                CircleCrypto.record(epoch1Identity, driveScope, INVITER_ID, inviterSelf.key.publicKey),
            ),
            deviceOf(
                JOINER_ID,
                joinerSelf.key.kem,
                CircleCrypto.record(epoch1Identity, driveScope, JOINER_ID, joinerSelf.key.publicKey),
            ),
            deviceOf(
                OUTSIDER_ID,
                outsiderSelf.key.kem,
                CircleCrypto.record(epoch1Identity, driveScope, OUTSIDER_ID, outsiderSelf.key.publicKey),
            ),
        )

        val outcome = carrier.processSecretBoxes(
            deviceId = JOINER_ID,
            entries = listOf(CrossDevicePacketEntry(validManifest, "f_drive_refresh_2", NOW_MS)),
            serverNowMs = NOW_MS,
            directory = driveDirectory,
        ).getOrThrow()

        assertEquals(1, outcome.adoptedCount)
        assertEquals(0, outcome.rejectedCount)
        assertEquals(EPOCH_TWO, outcome.state.identity?.epoch)
        assertEquals(1L, outcome.state.previousIdentity?.epoch)
        assertTrue(INVITER_ID in outcome.state.trusted)
        assertTrue(OUTSIDER_ID in outcome.state.removedDeviceIds)
        assertEquals(listOf("sb_drive_refresh_2"), outcome.deletedPacketIds)
        assertEquals(1L, circleStore.existing(JOINER_ID)?.previousIdentity?.epoch)
    }

    private data class RotationBoxSpec(
        val state: CircleMembershipState,
        val targetDeviceId: String,
        val directory: List<DeviceExchangeDeviceRecord>,
        val sender: E2eSelf,
        val packetId: String,
        val epoch: Long,
        val senderName: String = "PC",
    )

    private suspend fun publishRotationBox(
        carrier: CloudSdkDriveCircleCarrier,
        spec: RotationBoxSpec,
    ): CrossDevicePacketManifest {
        val steps = spec.state.remove(
            targetDeviceId = spec.targetDeviceId,
            directory = spec.directory,
            scope = driveScope,
            self = spec.sender,
            boxId = spec.packetId,
            nowMs = NOW_MS,
        )
        val box = steps.filterIsInstance<CircleStep.Send>()
            .first { it.frame.type == "circle-box-put" }
            .frame.members.getAsJsonObject("box")
        return carrier.publishSecretBox(
            spec.packetId,
            DriveCommandParty(spec.sender.deviceId, spec.senderName),
            DriveCommandParty(JOINER_ID, "Phone"),
            spec.epoch.toString(),
            spec.epoch,
            box.toString(),
            NOW_MS,
        ).getOrThrow()
    }

    private fun driveLink(inviter: E2eSelf): CircleLink = CircleLink(
        E2eBytes.b64url(E2eRandom.secure.next(LINK_ID_BYTES)),
        E2eBytes.b64url(E2eRandom.secure.next(CircleCrypto.SECRET_LENGTH)),
        inviter.deviceId,
        E2eBytes.b64url(E2eBytes.sha256(inviter.key.publicKey)),
        EXPIRES_AT_UNIX,
        null,
        null,
        null,
        null,
        true,
    )

    private fun deviceOf(
        deviceId: String,
        kem: String,
        circle: com.sza.core.exchange.directory.DeviceExchangeCircleRecord,
    ) =
        SftpRendezvousDevice(
            deviceId = deviceId,
            deviceName = "Device",
            product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
            productVersion = null,
            platform = SftpRendezvousDevice.PLATFORM_ANDROID,
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = NOW_MS,
            writtenAtMs = NOW_MS,
            ttlSeconds = DEFAULT_TTL,
            capabilities = CIRCLE_CAPABILITIES,
            e2eKem = kem,
            circle = circle,
        )

    private fun coreRecord(deviceId: String, kem: String, identity: CircleIdentity) = DeviceExchangeDeviceRecord(
        deviceId = deviceId,
        deviceName = "Device",
        product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
        productVersion = null,
        platform = SftpRendezvousDevice.PLATFORM_ANDROID,
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = NOW_MS,
        writtenAtMs = NOW_MS,
        ttlSeconds = DEFAULT_TTL,
        receiver = null,
        offlineReason = null,
        capabilities = CIRCLE_CAPABILITIES,
        e2eKem = kem,
        lastSeenMs = null,
        circle = CircleCrypto.record(identity, driveScope, deviceId, checkNotNull(CircleCrypto.decodeKem(kem))),
    )

    private fun toCore(key: LegacyE2eDeviceKey): CoreE2eDeviceKey {
        val scalar = key.exportPrivateForSecretStore()
        return try {
            CoreE2eDeviceKey.fromPrivate(scalar)
        } finally {
            scalar.fill(0)
        }
    }

    private class InMemoryCircleStore : DeviceExchangeCircleStore {
        private val states = LinkedHashMap<String, CircleMembershipState>()
        override suspend fun existing(deviceId: String): CircleMembershipState? = states[deviceId]
        override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
            states[deviceId] = state
            return true
        }
        override suspend fun forget(deviceId: String) {
            states.remove(deviceId)
        }
    }

    private class StaticKeyStore(
        private val keys: Map<String, LegacyE2eDeviceKey>,
    ) : DeviceExchangeE2eKeyStore {
        override suspend fun keyFor(deviceId: String): LegacyE2eDeviceKey? = keys[deviceId]
        override suspend fun existing(deviceId: String): LegacyE2eDeviceKey? = keys[deviceId]
        override suspend fun forget(deviceId: String) = Unit
    }

    private class FakeTransferRepo : CrossDeviceTransferRepository {
        val entries = mutableListOf<CrossDevicePacketEntry>()
        val uploadedFileCounts = mutableListOf<Int>()
        var serverNowMs: Long = NOW_MS

        override suspend fun publishPacket(
            manifest: CrossDevicePacketManifest,
            files: List<OutgoingPacketFile>,
            onProgress: ((Long) -> Unit)?,
        ): Result<CrossDevicePacketManifest> {
            uploadedFileCounts += files.size
            return Result.success(manifest)
        }

        override suspend fun listQueue(): Result<CrossDeviceQueueSnapshot> =
            Result.success(CrossDeviceQueueSnapshot(entries.toList(), emptyList(), serverNowMs))

        override suspend fun openPayload(entry: CrossDevicePacketEntry, fileName: String): Result<InputStream> =
            Result.failure(UnsupportedOperationException())

        override suspend fun deletePacket(entry: CrossDevicePacketEntry): Result<Unit> {
            entries.removeAll { it.packetId == entry.packetId }
            return Result.success(Unit)
        }

        override suspend fun purgeExpired(snapshot: CrossDeviceQueueSnapshot): Result<Int> = Result.success(0)

        override suspend fun readStorageQuota(): Result<DriveQuota> = Result.success(DriveQuota(null, 0L))
    }

    private companion object {
        const val INVITER_ID = "dev-inviter-a"
        const val JOINER_ID = "dev-joiner-b"
        const val OUTSIDER_ID = "dev-outsider-c"
        const val SAMPLE_BOX = "{\"v\":1,\"from\":\"dev-inviter-a\",\"ct\":\"abc\"}"
        const val NOW_MS = 1_700_000_000_000L
        const val EXPIRES_AT_UNIX = 1_800_000_000L
        const val LINK_ID_BYTES = 16
        const val LINK_TTL_MS = 600_000L
        const val DEFAULT_TTL = 60L
        const val FRESH_AGE_SECONDS = 30L
        const val EXPIRED_JOIN_AGE_SECONDS = 601L
        const val ONE_DAY = 1L
        const val EPOCH_TWO = 2L
        const val EPOCH_THREE = 3L
        val CIRCLE_CAPABILITIES = listOf(
            SftpRendezvousDevice.CAPABILITY_E2E_V1,
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
        )
    }
}
