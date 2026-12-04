package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eOpenFailure
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.exchange.StandardSettingsSerializer
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DEVICE-EXCHANGE 1.28 items GZ, HB and HC for the `fms_a` sealed standard: the vendored rung 1 vectors of
 * `vectors/settings-standard-v2/` replayed against this program's box code, and the recipient and failure rules of
 * [ExchangeSealedSettings] on the same wire.
 */
class ExchangeSealedSettingsTest {

    private val vectorDevices: Map<String, JsonObject> by lazy {
        json("00-test-devices.json").getAsJsonArray("devices").map { it.asJsonObject }
            .associateBy { it.get("name").asString }
    }

    private val alice = Peer("dev-a")
    private val bob = Peer("dev-b")
    private val carol = Peer("dev-c")
    private val mallory = Peer("dev-m")

    @Test
    fun `the vendored vectors are exactly the files the provenance hashes`() {
        val listed = HASH_LINE.findAll(text("PROVENANCE.txt")).associate { it.groupValues[2] to it.groupValues[1] }

        assertEquals(VECTOR_FILES, listed.keys)
        listed.forEach { (name, hash) ->
            val withoutCarriageReturns = bytes(name).filter { it != CARRIAGE_RETURN }.toByteArray()
            assertEquals(name, hash, E2eBytes.hex(E2eBytes.sha256(withoutCarriageReturns)))
        }
    }

    @Test
    fun `the stored box of vector 04 opens for both recipients under the web context`() {
        val expected = json("08-clear-payload-expected.json").getAsJsonObject("clearPayload")

        listOf("web-a", "web-b").forEach { name ->
            val result = E2eSealedBox.open(vectorBox(), WEB_CONTEXT, vectorSelf(name), ::trustsWebA)

            assertTrue(name, result is E2eOpenResult.Opened)
            assertEquals(name, expected, (result as E2eOpenResult.Opened).payload)
        }
    }

    @Test
    fun `a device enrolled after the save has no box entry in the vector`() {
        val result = E2eSealedBox.open(vectorBox(), WEB_CONTEXT, vectorSelf("web-new"), ::trustsWebA)

        assertEquals(E2eOpenResult.Failed(E2eOpenFailure.NO_ENTRY), result)
    }

    @Test
    fun `another context or a changed byte of the vector fails authentication`() {
        val self = vectorSelf("web-a")
        val tampered = vectorBox().deepCopy().also { box ->
            val ciphertext = E2eBytes.fromB64url(box.get("ct").asString)
            ciphertext[0] = (ciphertext[0].toInt() xor 1).toByte()
            box.addProperty("ct", E2eBytes.b64url(ciphertext))
        }

        assertEquals(
            E2eOpenResult.Failed(E2eOpenFailure.BAD_TAG),
            E2eSealedBox.open(vectorBox(), "settings:fms_win", self, ::trustsWebA),
        )
        assertEquals(
            E2eOpenResult.Failed(E2eOpenFailure.BAD_TAG),
            E2eSealedBox.open(tampered, WEB_CONTEXT, self, ::trustsWebA),
        )
    }

    @Test
    fun `a kept key that differs from the sender key of the vector is refused before opening`() {
        val keptTamperedKey = E2eDeviceKey.decodeKem(vectorKem("web-tampered"))
        val result = E2eSealedBox.open(vectorBox(), WEB_CONTEXT, vectorSelf("web-b")) { from, key ->
            from == "dev-web-a" && keptTamperedKey?.contentEquals(key) == true
        }

        assertEquals(E2eOpenResult.Failed(E2eOpenFailure.UNTRUSTED_SENDER), result)
    }

    @Test
    fun `the web box of the vector is not a settings box of this program`() {
        val webA = vectorSelf("web-a")
        val sealing = ExchangeSealing(webA, emptyList(), emptyMap(), emptyMap())
        val payload = json("04-get-standard-sealed-payload-response.json").get("settingsPayload").asString

        assertEquals(SealedSettingsOpening.SealedFailed, ExchangeSealedSettings.open(payload, sealing))
    }

    @Test
    fun `a sealed standard opens for the sender and for a trusted listed device`() {
        val payload = sealedFromAlice(bob)
        val box = requireNotNull(ExchangeSettingsEnvelopes.parseSealedBox(payload))

        assertTrue(payload.startsWith("""{"version":2,"sealed":{"""))
        assertEquals(listOf(alice.id, bob.id), box.getAsJsonArray("keys").map { it.asJsonObject.get("to").asString })
        assertEquals(
            SealedSettingsOpening.Opened(CLEAR),
            ExchangeSealedSettings.open(payload, sealing(bob, trusted = mapOf(alice.id to alice.key.kem))),
        )
        assertEquals(SealedSettingsOpening.Opened(CLEAR), ExchangeSealedSettings.open(payload, sealing(alice)))
    }

    @Test
    fun `a device added after the save is not addressed whatever its trust says of the sender`() {
        val payload = sealedFromAlice(bob)

        assertEquals(
            SealedSettingsOpening.NotAddressed,
            ExchangeSealedSettings.open(payload, sealing(carol, trusted = mapOf(alice.id to alice.key.kem))),
        )
        assertEquals(
            SealedSettingsOpening.NotAddressed,
            ExchangeSealedSettings.open(payload, sealing(carol, trusted = mapOf(alice.id to mallory.key.kem))),
        )
    }

    @Test
    fun `a sender key that differs from the kept one is key-changed`() {
        val result = ExchangeSealedSettings.open(
            sealedFromAlice(bob),
            sealing(bob, trusted = mapOf(alice.id to mallory.key.kem)),
        )

        assertEquals(SealedSettingsOpening.KeyChanged, result)
    }

    @Test
    fun `a sender with no kept key is sealed-failed and not key-changed`() {
        val result = ExchangeSealedSettings.open(sealedFromAlice(bob), sealing(bob))

        assertEquals(SealedSettingsOpening.SealedFailed, result)
    }

    @Test
    fun `a changed byte, a foreign wrapper and an oversized payload open nothing`() {
        val payload = sealedFromAlice(bob)
        val box = requireNotNull(ExchangeSettingsEnvelopes.parseSealedBox(payload)).deepCopy()
        val ciphertext = E2eBytes.fromB64url(box.get("ct").asString)
        ciphertext[0] = (ciphertext[0].toInt() xor 1).toByte()
        box.addProperty("ct", E2eBytes.b64url(ciphertext))
        val reader = sealing(bob, trusted = mapOf(alice.id to alice.key.kem))
        val oversized = payload.dropLast(2) + " ".repeat(ExchangeSettingsEnvelopes.MAX_SEALED_PAYLOAD_BYTES) + "}}"

        listOf(
            ExchangeSettingsEnvelopes.buildSealedPayload(box),
            """{"version":1,"groups":{}}""",
            """{"version":2}""",
            "not json",
            oversized,
        ).forEach { settingsPayload ->
            assertEquals(
                settingsPayload.take(SNIPPET),
                SealedSettingsOpening.SealedFailed,
                ExchangeSealedSettings.open(settingsPayload, reader),
            )
        }
    }

    @Test
    fun `an inner version above 1 is format-unsupported and a damaged inner object is sealed-failed`() {
        val reader = sealing(bob, trusted = mapOf(alice.id to alice.key.kem))
        val newer = requireNotNull(sealWith("""{"version":2,"groups":{}}""", alice, bob))
        val damaged = requireNotNull(sealWith("""{"version":1,"groups":[]}""", alice, bob))

        assertEquals(SealedSettingsOpening.FormatUnsupported, ExchangeSealedSettings.open(newer, reader))
        assertEquals(SealedSettingsOpening.SealedFailed, ExchangeSealedSettings.open(damaged, reader))
    }

    @Test
    fun `a device without its own key seals nothing and has no recipients`() {
        val keyless = ExchangeSealing(null, emptyList(), emptyMap(), emptyMap())
        val devices = listOf(device(bob.id, bob.key.kem, 1L))

        assertNull(ExchangeSealedSettings.seal(CLEAR, keyless, devices))
        assertTrue(ExchangeSealedSettings.recipients(keyless, devices).isEmpty())
        assertEquals(SealedSettingsOpening.SealedFailed, ExchangeSealedSettings.open(sealedFromAlice(bob), keyless))
    }

    @Test
    fun `the recipients are this device then the 39 newest trusted devices of this product`() {
        val peers = (1..PEERS).map { Peer("dev-$it") }
        val devices = peers.mapIndexed { index, peer -> device(peer.id, peer.key.kem, index.toLong()) } +
            device("dev-other", bob.key.kem, Long.MAX_VALUE, product = "fms-web") +
            device("dev-untrusted", bob.key.kem, Long.MAX_VALUE - 1) +
            device("dev-keyless", null, Long.MAX_VALUE - 2) +
            device(alice.id, alice.key.kem, Long.MAX_VALUE - 3)
        val states = peers.associate { it.id to ExchangeSealState.TRUSTED } +
            ("dev-keyless" to ExchangeSealState.TRUSTED) +
            ("dev-untrusted" to ExchangeSealState.KEY_CHANGED)

        val recipients = ExchangeSealedSettings.recipients(sealing(alice, states = states), devices)

        assertEquals(E2eSealedBox.MAX_RECIPIENTS, recipients.size)
        assertEquals(alice.id, recipients.first().deviceId)
        assertEquals(
            peers.drop(PEERS - (E2eSealedBox.MAX_RECIPIENTS - 1)).map { it.id }.reversed(),
            recipients.drop(1).map { it.deviceId },
        )
    }

    @Test
    fun `a standard at the clear bound sealed to 40 devices fits the outer bound`() {
        val peers = (1..E2eSealedBox.MAX_RECIPIENTS).map { Peer("dev-$it") }
        val devices = peers.map { device(it.id, it.key.kem, 1L) }
        val states = peers.associate { it.id to ExchangeSealState.TRUSTED }
        val prefix = """{"version":1,"groups":{"general":{"k":""""
        val suffix = """"}}}"""
        val filler = ExchangeSettingsEnvelopes.MAX_CLEAR_BYTES - prefix.length - suffix.length
        val clear = prefix + "a".repeat(filler) + suffix

        val payload = ExchangeSealedSettings.seal(clear, sealing(alice, states = states), devices)

        assertTrue(StandardSettingsSerializer.fitsClearBound(clear))
        assertNotNull(payload)
        assertTrue(payload!!.toByteArray(Charsets.UTF_8).size <= ExchangeSettingsEnvelopes.MAX_SEALED_PAYLOAD_BYTES)
        val box = requireNotNull(ExchangeSettingsEnvelopes.parseSealedBox(payload))
        assertEquals(E2eSealedBox.MAX_RECIPIENTS, box.getAsJsonArray("keys").size())
    }

    @Test
    fun `a clear payload that seals above the outer bound is not sent`() {
        val clear = """{"version":1,"groups":{"general":{"k":"${"a".repeat(OVERSIZED_CLEAR)}"}}}"""

        assertNull(ExchangeSealedSettings.seal(clear, sealing(alice), emptyList()))
    }

    @Test
    fun `excluded keys injected into an opened standard are ignored on read`() {
        val clear = """{"version":1,"groups":{"general":{"language":"uk","device_key":"k","defaultPassword":"p",""" +
            """"lastUsedResourceId":"7"},"deviceKey":{"x":"y"},""" +
            """"appearance":{"auth_session_1":"s","colorTheme":"DARK"}}}"""
        val payload = requireNotNull(sealWith(clear, alice, bob))

        val opened = ExchangeSealedSettings.open(payload, sealing(bob, trusted = mapOf(alice.id to alice.key.kem)))
        val applied = StandardSettingsSerializer.deserializeAndApply(
            AppSettings(),
            (opened as SealedSettingsOpening.Opened).clearJson,
        )

        assertEquals(AppSettings().copy(language = "uk", colorTheme = "DARK"), applied)
    }

    @Test
    fun `the settings we save carry no excluded key before sealing`() {
        val clear = StandardSettingsSerializer.serialize(AppSettings())
        val keys = mutableSetOf<String>()
        collectKeys(JsonParser.parseString(clear), keys)

        assertFalse(keys.any(StandardSettingsSerializer::isMandatoryExcluded))
        assertEquals(StandardSettingsSerializer.Inspection.OK, StandardSettingsSerializer.inspect(clear))
    }

    private fun sealedFromAlice(vararg readers: Peer): String = requireNotNull(sealWith(CLEAR, alice, *readers))

    private fun sealWith(clear: String, sender: Peer, vararg readers: Peer): String? {
        val devices = readers.map { device(it.id, it.key.kem, 1L) }
        val states = readers.associate { it.id to ExchangeSealState.TRUSTED }
        return ExchangeSealedSettings.seal(clear, sealing(sender, states = states), devices)
    }

    private fun sealing(
        peer: Peer,
        trusted: Map<String, String> = emptyMap(),
        states: Map<String, ExchangeSealState> = emptyMap(),
    ) = ExchangeSealing(E2eSelf(peer.id, peer.key), emptyList(), states, trusted)

    private fun device(
        id: String,
        kem: String?,
        updatedAtMs: Long,
        product: String = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
    ) = SftpRendezvousDevice(
        deviceId = id,
        deviceName = id,
        product = product,
        productVersion = null,
        platform = null,
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = updatedAtMs,
        writtenAtMs = updatedAtMs,
        ttlSeconds = TTL_SECONDS,
        e2eKem = kem,
    )

    private fun collectKeys(element: com.google.gson.JsonElement, into: MutableSet<String>) {
        if (element.isJsonObject) {
            element.asJsonObject.entrySet().forEach { (key, value) ->
                into.add(key)
                collectKeys(value, into)
            }
        }
    }

    private fun vectorSelf(name: String): E2eSelf {
        val device = vectorDevices.getValue(name)
        return E2eSelf(
            device.get("deviceId").asString,
            E2eDeviceKey.fromPrivate(E2eBytes.fromHex(device.get("privateKey").asString)),
        )
    }

    private fun vectorKem(name: String): String =
        vectorDevices.getValue(name).getAsJsonObject("e2eKey").get("kem").asString

    private fun trustsWebA(from: String, key: ByteArray): Boolean =
        from == "dev-web-a" && E2eDeviceKey.decodeKem(vectorKem("web-a"))?.contentEquals(key) == true

    private fun vectorBox(): JsonObject = requireNotNull(
        ExchangeSettingsEnvelopes.parseSealedBox(
            json("04-get-standard-sealed-payload-response.json").get("settingsPayload").asString,
        ),
    )

    private fun json(name: String): JsonObject = JsonParser.parseString(text(name)).asJsonObject

    private fun text(name: String): String = bytes(name).toString(Charsets.UTF_8)

    private fun bytes(name: String): ByteArray {
        val resource = javaClass.classLoader?.getResource("$RESOURCES/$name")
        return requireNotNull(resource) { "missing test resource $RESOURCES/$name" }.readBytes()
    }

    private class Peer(val id: String) {
        val key: E2eDeviceKey = E2eDeviceKey.generate()
    }

    private companion object {
        const val RESOURCES = "device-exchange/settings-standard-v2"
        const val WEB_CONTEXT = "settings:fms_web"
        const val CLEAR = """{"version":1,"groups":{"general":{"language":"uk"}}}"""
        const val CARRIAGE_RETURN = 13.toByte()
        const val TTL_SECONDS = 3600L
        const val PEERS = 45
        const val SNIPPET = 40
        const val OVERSIZED_CLEAR = 100_000
        val HASH_LINE = Regex("""(?m)^([0-9a-f]{64})\s+(\S+)$""")
        val VECTOR_FILES = setOf(
            "00-test-devices.json",
            "01-save-standard-sealed-request.json",
            "02-save-standard-response.json",
            "03-get-standard-request.json",
            "04-get-standard-sealed-payload-response.json",
            "05-refused-web-plaintext-incompatible.json",
            "06-refused-sealed-invalid-payload.json",
            "07-web-exclusion-manifest.json",
            "08-clear-payload-expected.json",
        )
    }
}
