package com.sza.fastmediasorter.domain.model

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eDeviceKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** FMSAND-6069: phone-side one-shot `circle-join` payload, ack, and auto-join request codec tests. */
class WearCircleJoinCodecTest {

    private val phoneKey = E2eDeviceKey.generate()
    private val watchKey = E2eDeviceKey.generate()
    private val linkId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 5).toByte() })

    @Test
    fun `payload round-trips and redacts boxJson and linkId in toString`() {
        val payload = WearCircleJoinPayload(
            requestId = "r-10",
            linkId = linkId,
            watchDeviceId = "WATCH-1",
            phoneDeviceId = "PHONE-1",
            phoneE2eKem = phoneKey.kem,
            boxJson = """{"v":1,"ct":"top-secret-box"}""",
        )

        val parsed = WearCircleJoinCodec.parse(WearCircleJoinCodec.serialize(payload))
            as WearCircleJoinParseResult.Parsed

        assertEquals(payload, parsed.payload)
        assertFalse(payload.toString().contains("top-secret-box"))
        assertFalse(payload.toString().contains(linkId))
    }

    @Test
    fun `unknown formatVersion returns UnsupportedVersion preserving requestId`() {
        val bytes = """{"requestId":"r-99","formatVersion":5,"box":"x"}""".toByteArray()

        assertEquals(
            WearCircleJoinParseResult.UnsupportedVersion(version = 5, requestId = "r-99"),
            WearCircleJoinCodec.parse(bytes),
        )
    }

    @Test
    fun `invalid linkId or non-json box is malformed`() {
        val badLinkId = WearCircleJoinPayload(
            requestId = "r-11",
            linkId = "short",
            watchDeviceId = "WATCH-1",
            phoneDeviceId = "PHONE-1",
            phoneE2eKem = phoneKey.kem,
            boxJson = """{"v":1}""",
        )
        assertEquals(
            WearCircleJoinParseResult.Malformed,
            WearCircleJoinCodec.parse(WearCircleJoinCodec.serialize(badLinkId)),
        )

        val badBox = badLinkId.copy(linkId = linkId, boxJson = "not-json")
        assertEquals(
            WearCircleJoinParseResult.Malformed,
            WearCircleJoinCodec.parse(WearCircleJoinCodec.serialize(badBox)),
        )
    }

    @Test
    fun `ack and auto-join request survive round-trip and reject malformed input`() {
        val ack = WearCircleJoinAck(requestId = "r-12", joined = true)
        assertEquals(ack, WearCircleJoinCodec.parseAck(WearCircleJoinCodec.serializeAck(ack)))
        assertNull(WearCircleJoinCodec.parseAck("""{"joined":true}""".toByteArray()))

        val req = WearCircleAutoJoinRequest(
            requestId = "r-13",
            entryIdentity = "ex.example:44022/owner",
            watchDeviceId = "WATCH-1",
            watchE2eKem = watchKey.kem,
        )
        assertEquals(
            req,
            WearCircleJoinCodec.parseAutoJoinRequest(WearCircleJoinCodec.serializeAutoJoinRequest(req)),
        )
        assertFalse(req.toString().contains("ex.example"))
        assertNull(
            WearCircleJoinCodec.parseAutoJoinRequest(
                WearCircleJoinCodec.serializeAutoJoinRequest(req.copy(watchE2eKem = "bad-kem")),
            ),
        )
    }
}
