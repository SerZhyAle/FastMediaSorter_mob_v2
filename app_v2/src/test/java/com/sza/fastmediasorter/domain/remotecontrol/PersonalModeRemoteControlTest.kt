package com.sza.fastmediasorter.domain.remotecontrol

import android.content.Context
import com.google.gson.JsonObject
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.remotecontrol.RemoteCommandBench
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eVectorsGenerator
import com.sza.fastmediasorter.data.security.e2e.FixedRandom
import com.sza.fastmediasorter.domain.exchange.enrichCircleSealing
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.domain.remotecontrol.verbs.CommandsRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.StatusRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.VersionRemoteVerb
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.inject.Provider

/** Tests REMOTE-CONTROL 0.29 rules 32-36 (P9, P11, P16), device exec omission, and Personal -> Strict restore. */
class PersonalModeRemoteControlTest {

    private val clock = RemoteCommandBench.CLOCK_MS
    private val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 1).toByte() })
    private val circleSecret = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + 10).toByte() }
    private val serverScope = CircleCrypto.serverScope("exchange.example.net:9443", "owner")
    private val driveScope = CircleCrypto.driveScope()
    private val tabletKemBytes = E2eVectorsGenerator.deviceKey(RemoteCommandBench.CONTROLLER).publicKey
    private val tabletKem = E2eBytes.b64url(tabletKemBytes)

    private val repository = ModeAwareFakeRepository()
    private val prompter = CountingPrompter()
    private val readVerb = CountingVerb("read-verb", RemoteRiskClass.READS_USER_DATA, RemoteConfirm.GRANT)
    private val deviceConfirmVerb = CountingVerb("share remove", RemoteRiskClass.LEAVES_MACHINE, RemoteConfirm.DEVICE)
    private val handlers: Set<RemoteVerbHandler> by lazy {
        setOf(
            readVerb,
            deviceConfirmVerb,
            StatusRemoteVerb(repository),
            VersionRemoteVerb(),
            CommandsRemoteVerb(Provider { handlers }),
        )
    }
    private val decider by lazy { DecideRemoteCommandUseCase(repository, handlers, prompter) { clock } }

    @Test
    fun `P9 verified circle member bypasses switch grants and confirm-device prompts in personal mode`() {
        repository.listening.value = false
        repository.grants.value = emptyList()
        repository.personal = true
        val dir = RemoteControllerDirectory { RemoteControllerMembership.PRESENT }

        val readAnswer = runBlocking { decider(req("read-verb", "r1", personal = true, verified = true), dir) }.answer
        assertEquals(RemoteCommandAnswer.STATUS_DONE, readAnswer.status)
        assertEquals(1, readVerb.runs)
        assertEquals(0, prompter.asked)

        val confirmAnswer = runBlocking {
            decider(req("share remove", "r2", personal = true, verified = true), dir)
        }.answer
        assertEquals(RemoteCommandAnswer.STATUS_DONE, confirmAnswer.status)
        assertEquals(1, deviceConfirmVerb.runs)
        assertEquals(0, prompter.asked)

        val status = runBlocking { decider(req("status", "r3", personal = true, verified = true), dir) }.answer
        assertEquals(true, status.data?.get("listening")?.asBoolean)

        val commands = runBlocking { decider(req("commands", "r4", personal = true, verified = true), dir) }.answer
        val entries = commands.data?.getAsJsonArray("commands")?.map { it.asJsonObject }.orEmpty()
            .associateBy { it.get("name").asString }
        assertEquals("always", entries["read-verb"]?.getAsJsonObject("remote")?.get("access")?.asString)
        assertEquals("always", entries["share remove"]?.getAsJsonObject("remote")?.get("access")?.asString)

        assertEquals(4, repository.recentLog.value.size)
        assertTrue(repository.recentLog.value.all { it.verified })
        assertTrue(repository.grants.value.isEmpty())
    }

    @Test
    fun `unverified revoked and key-changed circle peers are rejected even with switch on and stale grant`() {
        repository.listening.value = true
        repository.grants.value = listOf(
            RemoteControllerGrant(
                deviceId = CONTROLLER,
                deviceName = "Tablet",
                verbs = mapOf("read-verb" to RemoteAccessLevel.ALWAYS),
            ),
        )
        val dir = RemoteControllerDirectory { RemoteControllerMembership.PRESENT }

        val rejected = runBlocking {
            decider(req("read-verb", "r-rej", personal = true, verified = false, rejected = true), dir)
        }.answer
        assertEquals(RemoteCommandAnswer.REASON_NOT_PERMITTED, rejected.reason)
        assertEquals(0, readVerb.runs)
        assertEquals(1, repository.grants.value.size)

        repository.listening.value = false
        val unverified = runBlocking {
            decider(req("read-verb", "r-unv", personal = true, verified = false, rejected = false), dir)
        }.answer
        assertEquals(RemoteCommandAnswer.REASON_NOT_PERMITTED, unverified.reason)
        assertEquals(0, readVerb.runs)
    }

    @Test
    fun `P11 local-only attempts are always refused and logged without arguments or secrets`() {
        repository.personal = true
        val dir = RemoteControllerDirectory { RemoteControllerMembership.PRESENT }
        val localOnly = listOf(
            "exchange mode personal",
            "exchange link",
            "exchange device-remove",
            "exchange devices",
            "setup listen",
            "setup mode",
            "offered add",
            "get circleSecret",
        )
        localOnly.forEachIndexed { index, verb ->
            val args = JsonObject().apply { addProperty("secret", "never-logged") }
            val answer = runBlocking {
                decider(req(verb, "p11-$index", personal = true, verified = true, args = args), dir)
            }.answer
            assertEquals(RemoteCommandAnswer.REASON_UNKNOWN_VERB, answer.reason)
            assertEquals(RemoteCommandAnswer.EXIT_USAGE, answer.exit)
            val logged = repository.recentLog.value.last()
            assertEquals(RemoteCommandLogEntry.REASON_LOCAL_ONLY_REFUSED, logged.reason)
            assertFalse(logged.verb.orEmpty().contains("never-logged"))
        }
    }

    @Test
    fun `device exec and runs-code are omitted on Android`() {
        val specs = RemoteVerbManifestGenerator.specs
        assertFalse(specs.any { it.name == "device exec" })
        assertFalse(specs.any { it.riskClass == RemoteRiskClass.RUNS_CODE })
    }

    @Test
    fun `Personal to Strict transition restores preserved grants_v3 and new-devices losslessly`() {
        val strictGrant = RemoteControllerGrant(
            deviceId = CONTROLLER,
            deviceName = "Tablet",
            verbs = mapOf("read-verb" to RemoteAccessLevel.ASK),
        )
        val template = mapOf(RemoteTransport.SERVER to mapOf("status" to RemoteAccessLevel.ALWAYS))
        repository.listening.value = true
        repository.grants.value = listOf(strictGrant)
        repository.newDeviceTemplates.value = template
        repository.personal = true

        val absentDir = RemoteControllerDirectory { RemoteControllerMembership.ABSENT }
        val revokedTurn = runBlocking {
            decider(req("read-verb", "r-abs", personal = true, verified = true), absentDir)
        }.answer
        assertEquals(RemoteCommandAnswer.REASON_NOT_PERMITTED, revokedTurn.reason)
        assertEquals(listOf(strictGrant), repository.grants.value)
        assertEquals(template, repository.newDeviceTemplates.value)

        // Switching back to Strict restores the exact prior grant and prompts according to ASK.
        repository.personal = false
        prompter.accept = false
        val presentDir = RemoteControllerDirectory { RemoteControllerMembership.PRESENT }
        val strictAnswer = runBlocking {
            decider(req("read-verb", "r-strict", personal = false, verified = false), presentDir)
        }.answer
        assertEquals(RemoteCommandAnswer.REASON_DECLINED, strictAnswer.reason)
        assertEquals(1, prompter.asked)
        assertEquals(listOf(strictGrant), repository.grants.value)
        assertEquals(template, repository.newDeviceTemplates.value)
    }

    @Test
    fun `enrichCircleSealing and answer manager enforce scope epoch revocation and mid-queue rotation`() {
        val identity = CircleIdentity(circleId, circleSecret, epoch = 2L)
        val linked = CircleMembershipState.strict().link(identity, mapOf(CONTROLLER to tabletKem))
        val validRecord = CircleCrypto.record(identity, serverScope, CONTROLLER, tabletKemBytes)
        val wrongEpochRecord = DeviceExchangeCircleRecord(id = circleId, epoch = 1L, tag = validRecord.tag)
        val base = ExchangeSealing(
            self = E2eVectorsGenerator.self(RemoteCommandBench.TARGET),
            recipients = emptyList(),
            states = emptyMap(),
            trusted = mapOf(CONTROLLER to tabletKem),
        )
        val verifier: (CircleMembershipState, SftpRendezvousDevice, ByteArray) -> Boolean = { st, d, scope ->
            st.mode == CircleMode.PERSONAL &&
                d.deviceId !in st.removedDeviceIds &&
                st.trusted[d.deviceId]?.let { it == d.e2eKem } != false &&
                CircleCrypto.isMember(st.identity!!, scope, d.deviceId, d.e2eKem, d.capabilities, d.circle)
        }

        val validPeer = peer(validRecord)
        val okSealing = enrichCircleSealing(base, linked, listOf(validPeer), serverScope, verifier)
        assertTrue(okSealing.isVerifiedCircleMember(CONTROLLER))

        val driveMismatch = enrichCircleSealing(base, linked, listOf(validPeer), driveScope, verifier)
        assertFalse(driveMismatch.isVerifiedCircleMember(CONTROLLER))
        assertTrue(driveMismatch.isRejectedCircleMember(CONTROLLER))

        val staleEpoch = enrichCircleSealing(base, linked, listOf(peer(wrongEpochRecord)), serverScope, verifier)
        assertFalse(staleEpoch.isVerifiedCircleMember(CONTROLLER))
        assertTrue(staleEpoch.isRejectedCircleMember(CONTROLLER))

        val missingDirectory = enrichCircleSealing(base, linked, devices = null, serverScope, verifier)
        assertFalse(missingDirectory.isVerifiedCircleMember(CONTROLLER))

        val strictCopy = enrichCircleSealing(base, linked.toStrict(), listOf(validPeer), serverScope, verifier)
        assertFalse(strictCopy.isPersonalMode)

        // End-to-end through RemoteCommandAnswerManager: valid circle frame runs with switch off.
        val bench = RemoteCommandBench(FixedRandom("personal-e2e"))
        var currentSealing = okSealing
        val reply = runBlocking { bench.manager.answer(bench.frame(bench.payload()), { currentSealing }) }
        assertEquals(
            RemoteCommandAnswer.STATUS_DONE,
            bench.open(requireNotNull(reply).envelope)?.get("status")?.asString,
        )

        // Rotating/revoking between open and turn-start refuses without modifying strict grants.
        val revokedState = linked.toStrict()
        currentSealing = base.copyWithCircle(
            circleMode = CircleMode.PERSONAL,
            verifiedCircleMembers = emptySet(),
            rejectedCircleMembers = setOf(CONTROLLER),
        )
        assertFalse(revokedState.mode == CircleMode.PERSONAL)
        val deniedReply = runBlocking {
            bench.manager.answer(bench.frame(bench.payload(), requestId = "req-rot"), { currentSealing })
        }
        assertEquals(
            RemoteCommandAnswer.REASON_NOT_PERMITTED,
            bench.open(requireNotNull(deniedReply).envelope, "req-rot")?.get("reason")?.asString,
        )
    }

    private fun peer(circle: DeviceExchangeCircleRecord?) = SftpRendezvousDevice(
        deviceId = CONTROLLER,
        deviceName = "Tablet",
        product = "fms-android",
        productVersion = "1.0",
        platform = "android",
        roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_CONSUMER),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = clock,
        writtenAtMs = clock,
        ttlSeconds = 60L,
        capabilities = listOf(
            SftpRendezvousDevice.CAPABILITY_E2E_V1,
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
        ),
        e2eKem = tabletKem,
        circle = circle,
    )

    private fun req(
        verb: String,
        id: String,
        personal: Boolean,
        verified: Boolean,
        rejected: Boolean = false,
        args: JsonObject = JsonObject(),
    ) = RemoteCommandRequest(
        requestId = id,
        fromDeviceId = CONTROLLER,
        verb = verb,
        args = args,
        issuedAtMillis = clock,
        ttlSeconds = 60,
        transport = RemoteTransport.SERVER,
        senderProduct = "fms-android",
        personalMode = personal,
        circleVerified = verified,
        circleRejected = rejected,
    )

    private class CountingVerb(
        private val name: String,
        riskClass: RemoteRiskClass,
        confirm: RemoteConfirm,
    ) : RemoteVerbHandler {
        var runs = 0
        override val spec = RemoteVerbSpec(name, name, riskClass, confirm)
        override fun describe(context: Context, args: JsonObject): String = name
        override suspend fun run(args: JsonObject): RemoteCommandAnswer {
            runs++
            return RemoteCommandAnswer.done()
        }
    }

    private class CountingPrompter : RemoteConsentPrompter {
        var accept = false
        var asked = 0
        override suspend fun ask(controllerName: String, handler: RemoteVerbHandler, args: JsonObject): Boolean {
            asked++
            return accept
        }
    }

    private class ModeAwareFakeRepository : RemoteControlRepository {
        var personal = false
        override val listening = MutableStateFlow(false)
        override val grants = MutableStateFlow<List<RemoteControllerGrant>>(emptyList())
        override val newDeviceTemplates = MutableStateFlow<Map<RemoteTransport, Map<String, RemoteAccessLevel>>>(
            emptyMap(),
        )
        override val recentLog = MutableStateFlow<List<RemoteCommandLogEntry>>(emptyList())
        private val ring = linkedMapOf<String, RemoteCommandAnswer>()

        override suspend fun setListening(on: Boolean) {
            listening.value = on
        }

        override suspend fun isPersonalMode(): Boolean = personal

        override suspend fun grant(deviceId: String, deviceName: String, transport: RemoteTransport) {
            grants.value = grants.value + RemoteControllerGrant(deviceId, deviceName, transport = transport)
        }

        override suspend fun revoke(deviceId: String, transport: RemoteTransport) {
            val key = RemoteControllerKey(deviceId, transport)
            grants.value = grants.value.filterNot { it.key == key }
        }

        override suspend fun applyCommandLevels(updates: List<RemoteControllerVerbUpdate>) = Unit

        override suspend fun restoreGrants(snapshots: Map<RemoteControllerKey, RemoteControllerGrant?>) = Unit

        override suspend fun findAnswered(controllerId: String, requestId: String): RemoteCommandAnswer? =
            ring["$controllerId/$requestId"]

        override suspend fun recordAnswered(
            controllerId: String,
            requestId: String,
            answer: RemoteCommandAnswer,
            keepUntilMillis: Long,
        ) {
            ring["$controllerId/$requestId"] = answer
        }

        override suspend fun appendLog(entry: RemoteCommandLogEntry) {
            recentLog.value = recentLog.value + entry
        }
    }

    private companion object {
        // The bench seals under the vector deviceId, not under the vector name its key is derived from.
        val CONTROLLER = E2eVectorsGenerator.deviceId(RemoteCommandBench.CONTROLLER)
    }
}
