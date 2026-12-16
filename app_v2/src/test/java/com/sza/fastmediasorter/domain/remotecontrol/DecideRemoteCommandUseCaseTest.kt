package com.sza.fastmediasorter.domain.remotecontrol

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.domain.remotecontrol.verbs.CommandsRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.StatusRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.VersionRemoteVerb
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.inject.Provider

/** Cases R1-R7, R10 and R12 of REMOTE-CONTROL section 4 against in-memory fakes. */
class DecideRemoteCommandUseCaseTest {

    private val clock = 1_800_000_000_000L
    private val repository = FakeRepository()
    private val prompter = FakePrompter()
    private val membership = mutableMapOf(CONTROLLER to RemoteControllerMembership.PRESENT)
    private val directory = RemoteControllerDirectory { membership[it] ?: RemoteControllerMembership.ABSENT }

    private val safeVerb = CountingVerb(RemoteVerbSpec("safe-verb", "s", RemoteRiskClass.SAFE, RemoteConfirm.GRANT))
    private val readVerb = CountingVerb(
        RemoteVerbSpec("read-verb", "r", RemoteRiskClass.READS_USER_DATA, RemoteConfirm.GRANT),
    )
    private val deviceVerb = CountingVerb(
        RemoteVerbSpec(
            "device-verb",
            "d",
            RemoteRiskClass.SAFE,
            RemoteConfirm.DEVICE,
            args = listOf(RemoteVerbArg("mode", RemoteArgKind.ENUM, "m", values = listOf("audio", "video"))),
        ),
    )

    // Lazy, not lateinit: tests read the specs before their first decide, and `commands` needs the finished set.
    private val handlers: Set<RemoteVerbHandler> by lazy {
        setOf(
            safeVerb,
            readVerb,
            deviceVerb,
            StatusRemoteVerb(repository),
            VersionRemoteVerb(),
            CommandsRemoteVerb(Provider { handlers }),
        )
    }
    private val decider by lazy { DecideRemoteCommandUseCase(repository, handlers, prompter) { clock } }

    private fun request(
        verb: String,
        id: String = "req-1",
        issuedAt: Long = clock,
        args: JsonObject = JsonObject(),
        from: String = CONTROLLER,
        transport: RemoteTransport = RemoteTransport.SERVER,
    ) = RemoteCommandRequest(id, from, verb, args, issuedAt, TTL_SECONDS, transport)

    private fun decide(request: RemoteCommandRequest) = runBlocking { decider(request, directory) }

    private fun listenWithController() {
        repository.listening.value = true
        repository.grants.value = listOf(RemoteControllerGrant(CONTROLLER, "Laptop"))
    }

    @Test
    fun `R1 switch off answers not-permitted and logs the request`() {
        repository.grants.value = listOf(RemoteControllerGrant(CONTROLLER, "Laptop"))
        val answer = decide(request("status")).answer
        assertEquals(RemoteCommandAnswer.REASON_NOT_PERMITTED, answer.reason)
        assertEquals(RemoteCommandAnswer.EXIT_PERMISSION, answer.exit)
        assertEquals(1, repository.log.size)
        assertEquals("status", repository.log.single().verb)
    }

    @Test
    fun `R2 untouched controller is refused, ticked defaults run safe and refuse reads`() {
        repository.listening.value = true
        assertEquals(RemoteCommandAnswer.REASON_NOT_PERMITTED, decide(request("status")).answer.reason)

        listenWithController()
        val status = decide(request("status", id = "req-2")).answer
        assertEquals(RemoteCommandAnswer.STATUS_DONE, status.status)
        assertEquals(true, status.data?.get("listening")?.asBoolean)
        assertEquals(0, prompter.asked)
        assertEquals(RemoteCommandAnswer.REASON_NOT_PERMITTED, decide(request("read-verb", id = "req-3")).answer.reason)

        runBlocking {
            repository.applyCommandLevels(
                listOf(
                    RemoteControllerVerbUpdate(
                        CONTROLLER,
                        "Laptop",
                        mapOf("read-verb" to RemoteAccessLevel.ASK),
                    ),
                ),
            )
        }
        prompter.accept = true
        assertEquals(RemoteCommandAnswer.STATUS_DONE, decide(request("read-verb", id = "req-4")).answer.status)
        assertEquals(1, prompter.asked)
        assertEquals("Laptop", prompter.lastController)
    }

    @Test
    fun `R20 per-command split allows one command of a class and refuses another`() {
        repository.listening.value = true
        val specs = handlers.map(RemoteVerbHandler::spec)
        repository.grants.value = listOf(
            RemoteControllerGrant(
                deviceId = CONTROLLER,
                deviceName = "Laptop",
                verbs = specs.associate {
                    it.name to if (it.name == "read-verb") RemoteAccessLevel.ALWAYS else RemoteAccessLevel.NO_ACCESS
                },
            ),
        )
        assertEquals(RemoteCommandAnswer.STATUS_DONE, decide(request("read-verb", id = "req-split-1")).answer.status)
        assertEquals(
            RemoteCommandAnswer.REASON_NOT_PERMITTED,
            decide(request("safe-verb", id = "req-split-2")).answer.reason,
        )
    }

    @Test
    fun `R3 a device-confirmed verb asks under always and is declined unanswered`() {
        listenWithController()
        prompter.accept = false
        val answer = decide(request("device-verb")).answer
        assertEquals(RemoteCommandAnswer.REASON_DECLINED, answer.reason)
        assertEquals(RemoteCommandAnswer.EXIT_STOPPED, answer.exit)
        assertEquals(1, prompter.asked)
        assertEquals(0, deviceVerb.runs)
    }

    @Test
    fun `R3b unshown consent prompt still answers declined on wire but logs prompt-not-shown`() {
        listenWithController()
        prompter.outcome = RemoteConsentOutcome.NOT_SHOWN
        val answer = decide(request("device-verb")).answer
        assertEquals(RemoteCommandAnswer.REASON_DECLINED, answer.reason)
        assertEquals(RemoteCommandAnswer.EXIT_STOPPED, answer.exit)
        assertEquals(RemoteCommandLogEntry.REASON_PROMPT_NOT_SHOWN, repository.log.last().reason)
    }

    @Test
    fun `R4 an unknown verb is unknown-verb and commands lists only remote handlers`() {
        listenWithController()
        assertEquals(RemoteCommandAnswer.REASON_UNKNOWN_VERB, decide(request("delete-all")).answer.reason)

        val manifest = decide(request("commands", id = "req-2")).answer.data
        val names = manifest?.getAsJsonArray("commands")?.map { it.asJsonObject.get("name").asString }.orEmpty()
        assertEquals(handlers.map { it.spec.name }.sorted(), names)
        assertTrue(manifest?.getAsJsonArray("commands")?.all { it.asJsonObject.has("remote") } == true)
    }

    @Test
    fun `commands returns live per-controller remote access and localized titles`() {
        repository.listening.value = true
        val specs = handlers.map(RemoteVerbHandler::spec)
        repository.grants.value = listOf(
            RemoteControllerGrant(
                deviceId = CONTROLLER,
                deviceName = "Laptop",
                verbs = specs.associate {
                    it.name to when (it.name) {
                        "read-verb" -> RemoteAccessLevel.ASK
                        "safe-verb" -> RemoteAccessLevel.NO_ACCESS
                        else -> RemoteAccessLevel.ALWAYS
                    }
                },
            ),
        )
        val localizedSpec = RemoteVerbSpec("playback-stop", "Stop", RemoteRiskClass.SAFE, RemoteConfirm.GRANT)
        val localizedVerb = CountingVerb(localizedSpec)
        var localSet: Set<RemoteVerbHandler> = emptySet()
        localSet = setOf(
            safeVerb,
            readVerb,
            localizedVerb,
            StatusRemoteVerb(repository),
            CommandsRemoteVerb(Provider { localSet }),
        )
        val localDecider = DecideRemoteCommandUseCase(repository, localSet, prompter) { clock }
        val args = JsonObject().apply { addProperty("lang", "ru") }
        val manifest = runBlocking { localDecider(request("commands", id = "req-lang", args = args), directory) }
            .answer.data
        val entries = manifest?.getAsJsonArray("commands")?.map { it.asJsonObject }.orEmpty()
            .associateBy { it.get("name").asString }
        assertEquals("no-access", entries["safe-verb"]?.getAsJsonObject("remote")?.get("access")?.asString)
        assertEquals("ask", entries["read-verb"]?.getAsJsonObject("remote")?.get("access")?.asString)
        assertEquals(
            "Остановить воспроизведение",
            entries["playback-stop"]?.getAsJsonObject("remote")?.get("title")?.asString,
        )
    }

    @Test
    fun `R5 an unknown argument member or a value outside the enum runs nothing`() {
        listenWithController()
        prompter.accept = true
        val unknown = JsonObject().apply { addProperty("path", "/sdcard") }
        val unknownAnswer = decide(request("safe-verb", args = unknown)).answer
        assertEquals(RemoteCommandAnswer.REASON_BAD_ARGUMENT, unknownAnswer.reason)
        val badValue = JsonObject().apply { addProperty("mode", "screen") }
        assertEquals(
            RemoteCommandAnswer.REASON_BAD_ARGUMENT,
            decide(request("device-verb", id = "req-2", args = badValue)).answer.reason,
        )
        assertEquals(0, safeVerb.runs)
        assertEquals(0, deviceVerb.runs)
        assertEquals(0, prompter.asked)
    }

    @Test
    fun `R6 the same box twice runs once and answers twice alike`() {
        listenWithController()
        val ahead = request("safe-verb", issuedAt = clock + DecideRemoteCommandUseCase.CLOCK_SKEW_MS - 1)
        val first = decide(ahead)
        val second = decide(ahead)
        assertEquals(1, safeVerb.runs)
        assertEquals(first.answer, second.answer)
        assertTrue(second.replayed)
        assertTrue(repository.keepUntil.single() >= ahead.issuedAtMillis + TTL_SECONDS * 1_000L)
        assertEquals(2, repository.log.size)
    }

    @Test
    fun `R7 a request older than its window or too far ahead is expired`() {
        listenWithController()
        val old = clock - TTL_SECONDS * 1_000L - DecideRemoteCommandUseCase.CLOCK_SKEW_MS - 1
        assertEquals(RemoteCommandAnswer.REASON_EXPIRED, decide(request("safe-verb", issuedAt = old)).answer.reason)
        val future = clock + DecideRemoteCommandUseCase.CLOCK_SKEW_MS + 1
        val answer = decide(request("safe-verb", id = "req-2", issuedAt = future)).answer
        assertEquals(RemoteCommandAnswer.REASON_EXPIRED, answer.reason)
        assertEquals(RemoteCommandAnswer.EXIT_NOT_PROVEN, answer.exit)
        assertEquals(0, safeVerb.runs)
    }

    @Test
    fun `R10 a controller gone from the account loses its grants at its next request`() {
        listenWithController()
        membership[CONTROLLER] = RemoteControllerMembership.ABSENT
        assertEquals(RemoteCommandAnswer.REASON_NOT_PERMITTED, decide(request("status")).answer.reason)
        assertTrue(repository.grants.value.isEmpty())
    }

    @Test
    fun `grants are isolated per carrier even when deviceId matches`() {
        repository.listening.value = true
        repository.grants.value = listOf(
            RemoteControllerGrant(CONTROLLER, "Laptop", transport = RemoteTransport.SERVER),
        )
        assertEquals(
            RemoteCommandAnswer.REASON_NOT_PERMITTED,
            decide(request("status", id = "req-gd-denied", transport = RemoteTransport.VIA_GD)).answer.reason,
        )

        repository.grants.value = listOf(
            RemoteControllerGrant(CONTROLLER, "Laptop", transport = RemoteTransport.SERVER),
            RemoteControllerGrant(CONTROLLER, "Laptop", transport = RemoteTransport.VIA_GD),
        )
        assertEquals(
            RemoteCommandAnswer.STATUS_DONE,
            decide(request("status", id = "req-gd-ok", transport = RemoteTransport.VIA_GD)).answer.status,
        )

        membership[CONTROLLER] = RemoteControllerMembership.ABSENT
        assertEquals(
            RemoteCommandAnswer.REASON_NOT_PERMITTED,
            decide(request("status", id = "req-gd-revoked", transport = RemoteTransport.VIA_GD)).answer.reason,
        )
        assertEquals(listOf(RemoteTransport.SERVER), repository.grants.value.map { it.transport })
    }

    @Test
    fun `an unreadable directory refuses for now and keeps the grants`() {
        listenWithController()
        membership[CONTROLLER] = RemoteControllerMembership.UNKNOWN
        assertEquals(RemoteCommandAnswer.REASON_BUSY, decide(request("status")).answer.reason)
        assertEquals(1, repository.grants.value.size)
    }

    @Test
    fun `R12 no base verb changes the switch or the grants`() {
        listenWithController()
        listOf("commands", "version", "status").forEachIndexed { index, verb ->
            assertEquals(RemoteCommandAnswer.STATUS_DONE, decide(request(verb, id = "req-$index")).answer.status)
        }
        assertTrue(repository.listening.value)
        assertEquals(listOf(RemoteControllerGrant(CONTROLLER, "Laptop")), repository.grants.value)
        assertFalse(handlers.any { it.spec.args.any { arg -> arg.name == "path" } })
    }

    private class CountingVerb(override val spec: RemoteVerbSpec) : RemoteVerbHandler {
        var runs = 0
        override fun describe(context: Context, args: JsonObject): String = spec.summary

        override suspend fun run(args: JsonObject): RemoteCommandAnswer {
            runs++
            return RemoteCommandAnswer.done()
        }
    }

    private class FakePrompter : RemoteConsentPrompter {
        var accept = false
        var outcome: RemoteConsentOutcome? = null
        var asked = 0
        var lastController: String? = null
        override suspend fun ask(controllerName: String, handler: RemoteVerbHandler, args: JsonObject): Boolean {
            asked++
            lastController = controllerName
            return accept
        }

        override suspend fun askOutcome(
            controllerName: String,
            handler: RemoteVerbHandler,
            args: JsonObject,
        ): RemoteConsentOutcome {
            val fixed = outcome
            if (fixed != null) {
                asked++
                lastController = controllerName
                return fixed
            }
            return super.askOutcome(controllerName, handler, args)
        }
    }

    // Inner: applying command levels needs the verb specs of the handlers the outer test wires up.
    private inner class FakeRepository : RemoteControlRepository {
        override val listening = MutableStateFlow(false)
        override val grants = MutableStateFlow<List<RemoteControllerGrant>>(emptyList())
        override val recentLog: Flow<List<RemoteCommandLogEntry>> = MutableStateFlow(emptyList())
        val log = mutableListOf<RemoteCommandLogEntry>()
        val keepUntil = mutableListOf<Long>()
        private val ring = mutableMapOf<String, RemoteCommandAnswer>()

        override suspend fun setListening(on: Boolean) {
            listening.value = on
        }

        override suspend fun grant(deviceId: String, deviceName: String, transport: RemoteTransport) {
            grants.value = grants.value + RemoteControllerGrant(deviceId, deviceName, transport = transport)
        }

        override suspend fun revoke(deviceId: String, transport: RemoteTransport) {
            val key = RemoteControllerKey(deviceId, transport)
            grants.value = grants.value.filterNot { it.key == key }
        }

        override suspend fun revokeCarrier(transport: RemoteTransport) {
            grants.value = grants.value.filterNot { it.transport == transport }
        }

        override suspend fun applyCommandLevels(updates: List<RemoteControllerVerbUpdate>) {
            val specs = handlers.map(RemoteVerbHandler::spec)
            val byKey = grants.value.associateBy(RemoteControllerGrant::key).toMutableMap()
            updates.forEach { update ->
                val updated = RemoteCommandGrantTable.applyVerbUpdates(
                    byKey[update.key],
                    update.deviceId,
                    update.deviceName,
                    update.changes,
                    specs,
                    update.transport,
                )
                if (updated == null) byKey.remove(update.key) else byKey[update.key] = updated
            }
            grants.value = byKey.values.toList()
        }

        override suspend fun restoreGrants(snapshots: Map<RemoteControllerKey, RemoteControllerGrant?>) {
            val byKey = grants.value.associateBy(RemoteControllerGrant::key).toMutableMap()
            snapshots.forEach { (key, snap) -> if (snap == null) byKey.remove(key) else byKey[key] = snap }
            grants.value = byKey.values.toList()
        }

        override suspend fun findAnswered(controllerId: String, requestId: String) = ring["$controllerId/$requestId"]

        override suspend fun recordAnswered(
            controllerId: String,
            requestId: String,
            answer: RemoteCommandAnswer,
            keepUntilMillis: Long,
        ) {
            ring["$controllerId/$requestId"] = answer
            keepUntil += keepUntilMillis
        }

        override suspend fun appendLog(entry: RemoteCommandLogEntry) {
            log += entry
        }
    }

    private companion object {
        const val CONTROLLER = "dev-laptop"
        const val TTL_SECONDS = 30
    }
}
