package com.sza.fastmediasorter.domain.model.transfer

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Unit tests for `CIRCLE_*` Drive manifests, validation bounds, and Drive-clock expiry (DEVICE-EXCHANGE 1.43 P23). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriveCirclePacketsTest {

    private val sender = DriveCommandParty("dev-inviter", "PC")
    private val target = DriveCommandParty("dev-joiner", "Phone")
    private val sampleBox = JSONObject().put("v", 1).put("from", "dev-inviter").put("ct", "abc").toString()

    @Test
    fun `join request round-trips as payload-less schema v2 with 600s ttl`() {
        val manifest = DriveCirclePackets.joinRequest(
            packetId = "cjr01",
            createdAtEpochMs = CREATED_MS,
            sender = sender,
            target = target,
            linkId = "linkId0123456789012345",
            proof = "proof01234567890123456789012345678901234567",
        )

        val encoded = CrossDevicePacketCodec.toJson(manifest)
        val json = JSONObject(encoded)
        assertEquals(CrossDevicePacketManifest.SCHEMA_V2, json.getInt("schemaVersion"))
        assertEquals("CIRCLE_JOIN_REQUEST", json.getString("payloadKind"))
        assertEquals(JOIN_TTL_SECONDS, json.getLong("ttlSeconds"))
        assertEquals(0, json.getJSONArray("fileNames").length())
        assertEquals(0L, json.getLong("totalSizeBytes"))
        assertEquals(manifest, CrossDevicePacketCodec.fromJson(encoded))
    }

    @Test
    fun `join box round-trips as payload-less schema v2 with 600s ttl`() {
        val manifest = DriveCirclePackets.joinBox(
            packetId = "cjb01",
            createdAtEpochMs = CREATED_MS,
            sender = sender,
            target = target,
            contextRef = "linkId0123456789012345",
            box = sampleBox,
        )

        val encoded = CrossDevicePacketCodec.toJson(manifest)
        val json = JSONObject(encoded)
        assertEquals("CIRCLE_JOIN_BOX", json.getString("payloadKind"))
        assertEquals(JOIN_TTL_SECONDS, json.getLong("ttlSeconds"))
        assertEquals("linkId0123456789012345", json.getString("contextRef"))
        assertTrue(json.getJSONObject("box").has("ct"))
        assertEquals(manifest, CrossDevicePacketCodec.fromJson(encoded))
    }

    @Test
    fun `secret box round-trips as payload-less schema v2 with 30-day ttl and epoch`() {
        val manifest = DriveCirclePackets.secretBox(
            packetId = "csb01",
            createdAtEpochMs = CREATED_MS,
            sender = sender,
            target = target,
            contextRef = "2",
            epoch = 2L,
            box = sampleBox,
        )

        val encoded = CrossDevicePacketCodec.toJson(manifest)
        val json = JSONObject(encoded)
        assertEquals("CIRCLE_SECRET_BOX", json.getString("payloadKind"))
        assertEquals(SECRET_TTL_SECONDS, json.getLong("ttlSeconds"))
        assertEquals(2L, json.getLong("epoch"))
        assertEquals("2", json.getString("contextRef"))
        assertEquals(manifest, CrossDevicePacketCodec.fromJson(encoded))
    }

    @Test
    fun `circle kinds without schema version 2 are skipped`() {
        val raw = JSONObject()
            .put("packetId", "cjr_v1")
            .put("createdAtEpochMs", CREATED_MS)
            .put("senderDeviceName", "PC")
            .put("targetDeviceName", "Phone")
            .put("payloadKind", "CIRCLE_JOIN_REQUEST")
            .put("fileNames", JSONArray())
            .put("totalSizeBytes", 0L)
            .put("linkId", "lid")
            .put("proof", "prf")

        assertNull(CrossDevicePacketCodec.fromJson(raw.toString()))
    }

    @Test
    fun `circle kinds reject missing fields, non-empty fileNames, and invalid epochs`() {
        val base = JSONObject()
            .put("packetId", "bad01")
            .put("createdAtEpochMs", CREATED_MS)
            .put("senderDeviceName", "PC")
            .put("targetDeviceName", "Phone")
            .put("schemaVersion", 2)
            .put("fileNames", JSONArray())
            .put("totalSizeBytes", 0L)

        // Missing proof on CIRCLE_JOIN_REQUEST.
        assertNull(
            CrossDevicePacketCodec.fromJson(
                JSONObject(base.toString())
                    .put("payloadKind", "CIRCLE_JOIN_REQUEST")
                    .put("linkId", "lid")
                    .toString(),
            ),
        )
        // Non-empty fileNames on payload-less CIRCLE_JOIN_BOX.
        assertNull(
            CrossDevicePacketCodec.fromJson(
                JSONObject(base.toString())
                    .put("payloadKind", "CIRCLE_JOIN_BOX")
                    .put("contextRef", "lid")
                    .put("box", JSONObject(sampleBox))
                    .put("fileNames", JSONArray().put("payload.bin"))
                    .toString(),
            ),
        )
        // Epoch 0 and overflow epoch on CIRCLE_SECRET_BOX.
        val zeroEpoch = JSONObject(base.toString())
            .put("payloadKind", "CIRCLE_SECRET_BOX")
            .put("contextRef", "0")
            .put("epoch", 0L)
            .put("box", JSONObject(sampleBox))
        val overflowEpoch = JSONObject(base.toString())
            .put("payloadKind", "CIRCLE_SECRET_BOX")
            .put("contextRef", "4294967296")
            .put("epoch", CrossDevicePacketCodec.MAX_CIRCLE_EPOCH + 1L)
            .put("box", JSONObject(sampleBox))
        val stringEpoch = JSONObject(base.toString())
            .put("payloadKind", "CIRCLE_SECRET_BOX")
            .put("contextRef", "2")
            .put("epoch", "2")
            .put("box", JSONObject(sampleBox))
        assertNull(CrossDevicePacketCodec.fromJson(zeroEpoch.toString()))
        assertNull(CrossDevicePacketCodec.fromJson(overflowEpoch.toString()))
        assertNull(CrossDevicePacketCodec.fromJson(stringEpoch.toString()))
        assertFalse(DriveCirclePackets.isValidEpoch(0L))
        assertFalse(DriveCirclePackets.isValidEpoch(CrossDevicePacketCodec.MAX_CIRCLE_EPOCH + 1L))
        assertTrue(DriveCirclePackets.isValidEpoch(CrossDevicePacketCodec.MAX_CIRCLE_EPOCH))
    }

    @Test
    fun `oversized circle box and manifest are rejected`() {
        val hugePayload = "a".repeat(CrossDevicePacketCodec.MAX_CIRCLE_BOX_BYTES + 1)
        val hugeBox = JSONObject().put("ct", hugePayload).toString()
        assertFalse(DriveCirclePackets.fitsBoxBound(hugeBox))
        val thrown = runCatching {
            DriveCirclePackets.joinBox("big01", CREATED_MS, sender, target, "lid", hugeBox)
        }.exceptionOrNull()
        assertNotNull(thrown)

        val oversizedManifest = JSONObject()
            .put("packetId", "huge01")
            .put("createdAtEpochMs", CREATED_MS)
            .put("senderDeviceName", "PC")
            .put("targetDeviceName", "Phone")
            .put("schemaVersion", 2)
            .put("payloadKind", "CIRCLE_JOIN_BOX")
            .put("fileNames", JSONArray())
            .put("totalSizeBytes", 0L)
            .put("contextRef", "lid")
            .put("box", JSONObject().put("ct", "x".repeat(CrossDevicePacketCodec.MAX_MANIFEST_BYTES)))
            .toString()
        assertNull(CrossDevicePacketCodec.fromJson(oversizedManifest))
    }

    @Test
    fun `circle packet expiry uses Drive clock only`() {
        val joinReq = DriveCirclePackets.joinRequest("e1", 0L, sender, target, "lid", "prf")
        val joinBox = DriveCirclePackets.joinBox("e2", 0L, sender, target, "lid", sampleBox)
        val secretBox = DriveCirclePackets.secretBox("e3", 0L, sender, target, "2", 2L, sampleBox)

        val joinJustBefore = CREATED_MS + TimeUnit.SECONDS.toMillis(JOIN_TTL_SECONDS) - 1L
        val joinJustAfter = CREATED_MS + TimeUnit.SECONDS.toMillis(JOIN_TTL_SECONDS) + 1L
        assertFalse(
            CrossDevicePacketExpiry.isExpired(CrossDevicePacketEntry(joinReq, "f1", CREATED_MS), joinJustBefore),
        )
        assertTrue(CrossDevicePacketExpiry.isExpired(CrossDevicePacketEntry(joinReq, "f1", CREATED_MS), joinJustAfter))
        assertFalse(
            CrossDevicePacketExpiry.isExpired(CrossDevicePacketEntry(joinBox, "f2", CREATED_MS), joinJustBefore),
        )
        assertTrue(
            CrossDevicePacketExpiry.isExpired(CrossDevicePacketEntry(joinBox, "f2", CREATED_MS), joinJustAfter),
        )

        val secretJustBefore = CREATED_MS + TimeUnit.SECONDS.toMillis(SECRET_TTL_SECONDS) - 1L
        val secretJustAfter = CREATED_MS + TimeUnit.SECONDS.toMillis(SECRET_TTL_SECONDS) + 1L
        assertFalse(
            CrossDevicePacketExpiry.isExpired(CrossDevicePacketEntry(secretBox, "f3", CREATED_MS), secretJustBefore),
        )
        assertTrue(
            CrossDevicePacketExpiry.isExpired(CrossDevicePacketEntry(secretBox, "f3", CREATED_MS), secretJustAfter),
        )
    }

    private companion object {
        const val CREATED_MS = 1_700_000_000_000L
        const val JOIN_TTL_SECONDS = 600L
        const val SECRET_TTL_SECONDS = 2_592_000L
    }
}
