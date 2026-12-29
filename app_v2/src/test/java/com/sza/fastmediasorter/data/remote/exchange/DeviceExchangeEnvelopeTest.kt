package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

/**
 * The phone's half of the rung 2 frame vectors of contract DEVICE-EXCHANGE section 7: the exact bytes it
 * writes for every envelope it sends, and the stream-ending inputs of 7.1.
 */
class DeviceExchangeEnvelopeTest {

    private val enroll = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_ENROLL) {
        addProperty("login", "serzh")
        addProperty("password", "Passw0rdTest")
        addProperty("deviceId", DEVICE_ID)
        addProperty("deviceName", "Pixel 8")
        addProperty("product", "fms-android")
        addProperty("productVersion", "2.6.1")
        addProperty("platform", "android")
        add("roles", JsonArray().apply { add("resource-producer") })
        addProperty("keepaliveSeconds", KEEPALIVE)
    }

    private val expected = mapOf(
        enroll to """{"schemaVersion":2,"type":"enroll","login":"serzh","password":"Passw0rdTest",""" +
            """"deviceId":"$DEVICE_ID","deviceName":"Pixel 8","product":"fms-android","productVersion":"2.6.1",""" +
            """"platform":"android","roles":["resource-producer"],"keepaliveSeconds":30}""",
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_HELLO) {
            addProperty("deviceId", DEVICE_ID)
            addProperty("deviceToken", TOKEN)
            addProperty("productVersion", "2.6.1")
            addProperty("keepaliveSeconds", KEEPALIVE)
        } to """{"schemaVersion":2,"type":"hello","deviceId":"$DEVICE_ID","deviceToken":"$TOKEN",""" +
            """"productVersion":"2.6.1","keepaliveSeconds":30}""",
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_PUBLISH) {
            add("resource", JsonParser.parseString(RESOURCE))
        } to """{"schemaVersion":2,"type":"publish","resource":$RESOURCE}""",
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CONNECT) {
            addProperty("resourceId", RESOURCE_ID)
        } to """{"schemaVersion":2,"type":"connect","resourceId":"$RESOURCE_ID"}""",
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CONNECT) {
            addProperty("shareId", SHARE_ID)
        } to """{"schemaVersion":2,"type":"connect","shareId":"$SHARE_ID"}""",
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_ATTACH) {
            addProperty("tunnelId", TUNNEL_ID)
        } to """{"schemaVersion":2,"type":"attach","tunnelId":"$TUNNEL_ID"}""",
        DeviceExchangeEnvelope.refused(DeviceExchangeEnvelope.REASON_VERSION_UNSUPPORTED) to
            """{"schemaVersion":2,"type":"refused","reason":"version-unsupported"}""",
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BYE) to """{"schemaVersion":2,"type":"bye"}""",
    )

    @Test
    fun `every envelope the phone sends is written byte for byte and reads back`() {
        expected.forEach { (envelope, json) ->
            assertEquals(json, envelope.encode())
            val frame = DeviceExchangeFrameCodec.frame(envelope)
            assertEquals(json, frame.copyOfRange(LENGTH_BYTES, frame.size).toString(Charsets.UTF_8))
            assertEquals(json.toByteArray().size, ByteBuffer.wrap(frame, 0, LENGTH_BYTES).int)
            val input = ByteArrayInputStream(frame)
            assertEquals(envelope, DeviceExchangeFrameCodec.read(input))
            assertNull(DeviceExchangeFrameCodec.read(input))
        }
    }

    @Test
    fun `a frame starts with a zero byte and a big-endian length`() {
        val frame = DeviceExchangeFrameCodec.frame(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BYE))
        assertEquals("00000020", frame.copyOfRange(0, LENGTH_BYTES).joinToString("") { "%02x".format(it) })
    }

    @Test
    fun `server envelopes decode to their members`() {
        val welcome = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"welcome","account":"serzh","publicEndpoint":"exchange.example.net:44022",""" +
                """"keepaliveSeconds":30,"features":["directory","tunnel"],"serverVersion":"0.1.0","later":1}"""
        )
        assertTrue(welcome.isKnown)
        assertEquals("exchange.example.net:44022", welcome.string("publicEndpoint"))
        assertEquals(KEEPALIVE, welcome.int("keepaliveSeconds"))
        val open = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"open","tunnelId":"$TUNNEL_ID","broadcastId":"$SHARE_ID","scheme":"rtsp"}"""
        )
        assertEquals("rtsp", open.string("scheme"))
        val answer = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"cast-result","accepted":false,"reason":"declined"}"""
        )
        assertEquals(false, answer.boolean("accepted"))
        assertEquals(DeviceExchangeEnvelope.REASON_DECLINED, answer.string(DeviceExchangeEnvelope.KEY_REASON))
    }

    @Test
    fun `every known type round-trips and an unknown one is kept but unknown`() {
        DeviceExchangeEnvelope.KNOWN_TYPES.forEach { type ->
            val envelope = DeviceExchangeEnvelope.of(type)
            assertEquals(envelope, DeviceExchangeEnvelope.decode(envelope.encode()))
        }
        // 37 through the account amendments, plus the eight clipboard envelopes of 22 items BW and BY, plus the
        // four admin envelopes (admin-auth, admin-auth-ok, admin-request, admin-reply), plus the two command frames
        // of 1.18 item GC, plus the sixteen ticket-channel envelopes of 1.20 item GK, plus the schedule frames of
        // 1.15 item FQ, the file-channel envelopes of 1.36 items HT-HZ, and the twelve circle-v1 envelopes of 1.43.
        assertEquals(KNOWN_TYPE_COUNT, DeviceExchangeEnvelope.KNOWN_TYPES.size)
        assertFalse(DeviceExchangeEnvelope.decode("""{"schemaVersion":2,"type":"ping"}""").isKnown)
    }

    @Test
    fun `circle-v1 envelopes encode and decode long epoch and keepDevices members`() {
        val boxPut = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_PUT) {
            addProperty(DeviceExchangeEnvelope.KEY_BOX_ID, PACKET_ID)
            addProperty(DeviceExchangeEnvelope.KEY_KIND, "secret")
            addProperty(DeviceExchangeEnvelope.KEY_CONTEXT_REF, "2")
            addProperty(DeviceExchangeEnvelope.KEY_EPOCH, 2L)
            add(DeviceExchangeEnvelope.KEY_BOX, JsonParser.parseString(BOX_STUB))
        }
        val decoded = DeviceExchangeEnvelope.decode(boxPut.encode())
        assertTrue(decoded.isKnown)
        assertEquals(2L, decoded.long(DeviceExchangeEnvelope.KEY_EPOCH))
        assertEquals(PACKET_ID, decoded.string(DeviceExchangeEnvelope.KEY_BOX_ID))
    }

    @Test
    fun `ticket channel frames encode and decode their members`() {
        val put = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_PUT) {
            addProperty(DeviceExchangeEnvelope.KEY_PACKET_ID, PACKET_ID)
            addProperty(DeviceExchangeEnvelope.KEY_SIZE, TICKET_SIZE)
            add(DeviceExchangeEnvelope.KEY_BOX, JsonParser.parseString(BOX_STUB))
        }
        val state = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_STATE) {
            add(DeviceExchangeEnvelope.KEY_PACKET_IDS, JsonArray().apply { add(PACKET_ID) })
        }
        val projectsGet = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_TICKET_PROJECTS_GET)
        listOf(
            put to """{"schemaVersion":2,"type":"ticket-put","packetId":"$PACKET_ID",""" +
                """"size":$TICKET_SIZE,"box":$BOX_STUB}""",
            state to """{"schemaVersion":2,"type":"ticket-state","packetIds":["$PACKET_ID"]}""",
            projectsGet to """{"schemaVersion":2,"type":"ticket-projects-get"}""",
            DeviceExchangeEnvelope.refused(DeviceExchangeEnvelope.REASON_NO_RECEIVER) to
                """{"schemaVersion":2,"type":"refused","reason":"no-receiver"}""",
            DeviceExchangeEnvelope.refused(DeviceExchangeEnvelope.REASON_DUPLICATE) to
                """{"schemaVersion":2,"type":"refused","reason":"duplicate"}""",
            DeviceExchangeEnvelope.refused(DeviceExchangeEnvelope.REASON_NOT_FOUND) to
                """{"schemaVersion":2,"type":"refused","reason":"not-found"}""",
        ).forEach { (envelope, json) ->
            assertEquals(json, envelope.encode())
            assertEquals(envelope, DeviceExchangeEnvelope.decode(json))
        }

        val ready = DeviceExchangeEnvelope.decode("""{"schemaVersion":2,"type":"ticket-ready"}""")
        val stored = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"ticket-stored","packetId":"$PACKET_ID",""" +
                """"storedAt":"2026-10-07T12:00:00Z"}"""
        )
        val arrived = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"ticket-arrived","count":2}"""
        )
        val ok = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"ticket-ok","packetId":"$PACKET_ID","storedAt":"2026-10-07T12:00:00Z"}"""
        )
        val states = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"ticket-states","records":[{"packetId":"$PACKET_ID",""" +
                """"stage":"answered","box":$BOX_STUB}]}"""
        )
        val projects = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"ticket-projects","box":$BOX_STUB}"""
        )
        val list = DeviceExchangeEnvelope.decode("""{"schemaVersion":2,"type":"ticket-list","since":0}""")
        val queue = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"ticket-queue","records":[],"more":false}"""
        )
        val get = DeviceExchangeEnvelope.decode("""{"schemaVersion":2,"type":"ticket-get","packetId":"$PACKET_ID"}""")
        val data = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"ticket-data","packetId":"$PACKET_ID","size":$TICKET_SIZE,"box":$BOX_STUB}"""
        )
        val ack = DeviceExchangeEnvelope.decode("""{"schemaVersion":2,"type":"ticket-ack","packetId":"$PACKET_ID"}""")
        val result = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"ticket-result","packetId":"$PACKET_ID","box":$BOX_STUB}"""
        )
        val projectsPut = DeviceExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"ticket-projects-put","box":$BOX_STUB}"""
        )
        listOf(ready, stored, arrived, ok, states, projects, list, queue, get, data, ack, result, projectsPut)
            .forEach { assertTrue(it.type, it.isKnown) }
        assertEquals(PACKET_ID, stored.string(DeviceExchangeEnvelope.KEY_PACKET_ID))
        assertEquals(2, arrived.int(DeviceExchangeEnvelope.KEY_COUNT))
        assertEquals(false, queue.boolean(DeviceExchangeEnvelope.KEY_MORE))
        assertEquals(0, list.int(DeviceExchangeEnvelope.KEY_SINCE))
    }

    @Test
    fun `a schemaVersion 1 peer is told apart from every other violation`() {
        assertThrows(DeviceExchangeLegacyPeerException::class.java) {
            DeviceExchangeEnvelope.decode("""{"schemaVersion":1,"type":"register"}""")
        }
        listOf(
            "[]",
            "not json",
            """{"type":"keepalive"}""",
            """{"schemaVersion":3,"type":"keepalive"}""",
            """{"schemaVersion":"2","type":"keepalive"}""",
            """{"schemaVersion":2}""",
            """{"schemaVersion":2,"type":""}""",
        ).forEach { body ->
            val thrown = assertThrows(body, DeviceExchangeWireException::class.java) {
                DeviceExchangeEnvelope.decode(body)
            }
            assertFalse(body, thrown is DeviceExchangeLegacyPeerException)
        }
    }

    @Test
    fun `broken frames end the stream`() {
        listOf(
            byteArrayOf(0, 0, 0, 0),
            ByteBuffer.allocate(LENGTH_BYTES).putInt(DeviceExchangeFrameCodec.MAX_FRAME_BODY + 1).array(),
            byteArrayOf(0, 0, 0, 10, '{'.code.toByte()),
            byteArrayOf(0, 0),
        ).forEach { bytes ->
            assertThrows(DeviceExchangeWireException::class.java) {
                DeviceExchangeFrameCodec.read(ByteArrayInputStream(bytes))
            }
        }
        val oversize = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_PUBLISH) {
            addProperty("name", "x".repeat(DeviceExchangeFrameCodec.MAX_FRAME_BODY))
        }
        assertThrows(DeviceExchangeWireException::class.java) { DeviceExchangeFrameCodec.frame(oversize) }
    }

    @Test
    fun `no secret reaches toString`() {
        assertFalse(enroll.toString().contains("Passw0rdTest"))
        assertEquals("DeviceExchangeEnvelope(type=enroll)", enroll.toString())
    }

    private companion object {
        const val LENGTH_BYTES = 4
        const val KNOWN_TYPE_COUNT = 98
        const val TICKET_SIZE = 1957
        const val PACKET_ID = "ticket-vector-s0045-a"
        const val BOX_STUB = """{"ct":"AAAA"}"""
        const val KEEPALIVE = 30
        const val DEVICE_ID = "AAECAwQFBgcICQoLDA0ODw"
        const val RESOURCE_ID = "EBESExQVFhcYGRobHB0eHw"
        const val SHARE_ID = "q3Vb7YtK0xP2mN9sLfR4wA"
        const val TOKEN = "dGhpcy1pcy1hLXRlc3QtZGV2aWNlLXRva2VuLTMyYg"
        const val TUNNEL_ID = "UFFSU1RVVldYWVpbXF1eXw"
        const val RESOURCE = """{"resourceId":"EBESExQVFhcYGRobHB0eHw","deviceId":"AAECAwQFBgcICQoLDA0ODw",""" +
            """"kind":"sftp-share","name":"Pixel 8","access":{"descriptor":"FMSSFTP1:h=192.168.1.23&p=2022"}}"""
    }
}
