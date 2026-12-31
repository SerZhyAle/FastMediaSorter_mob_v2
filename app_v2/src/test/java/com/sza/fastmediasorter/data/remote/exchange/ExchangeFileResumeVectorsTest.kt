package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentException
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentStream
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import org.bouncycastle.util.encoders.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Replays rung-1 conformance vectors `file-resume-v1` (`DEVICE-EXCHANGE` 1.45 items JC to JF).
 */
class ExchangeFileResumeVectorsTest {

    @Test
    fun `00 fixture matches segment constants, value key, nonces, and sealed box`() {
        val root = loadVector("00-transfer-fixture.json")
        val constants = root.getAsJsonObject("constants")
        assertEquals(E2eSegmentStream.SEGMENT_SIZE, constants.get("clearSegmentSize").asInt)
        assertEquals(E2eSegmentStream.SEALED_SEGMENT_SIZE, constants.get("sealedSegmentSize").asInt)
        assertEquals(DeviceExchangeAccountEntry.FEATURE_FILE_RESUME, constants.get("featureName").asString)

        val transfer = root.getAsJsonObject("transfer")
        val contentKey = E2eBytes.fromHex(transfer.get("contentKeyHex").asString)
        val fileValueKey = E2eSegmentStream.fileValueKey(contentKey)
        assertEquals(transfer.get("fileValueKeyHex").asString, E2eBytes.hex(fileValueKey))

        val opened = openFixtureBox(root)
        assertEquals(transfer.get("transferId").asString, opened.manifest.transferId)
        assertEquals(transfer.get("totalClearSize").asLong, opened.manifest.totalClearSize)
        assertEquals(transfer.get("contentKeyHex").asString, E2eBytes.hex(opened.contentKey))

        val segments = transfer.getAsJsonArray("segments")
        segments.forEach { elem ->
            val seg = elem.asJsonObject
            val idx = seg.get("index").asLong
            val isLast = seg.get("isLast").asBoolean
            assertEquals(seg.get("nonceHex").asString, E2eBytes.hex(E2eSegmentStream.nonce(idx, isLast)))
        }
    }

    @Test
    fun `01 resume on sealed segment borders continues nonces and reassembles whole files`() {
        val fixture = loadVector("00-transfer-fixture.json")
        val transfer = fixture.getAsJsonObject("transfer")
        val fileValueKey = E2eBytes.fromHex(transfer.get("fileValueKeyHex").asString)
        val priorSegments = listOf(
            Base64.decode(transfer.get("segment0ClearBase64").asString),
            Base64.decode(transfer.get("segment1ClearBase64").asString),
            Base64.decode(transfer.get("segment2ClearBase64").asString),
        )

        val root = loadVector("01-resume-segment-border.json")
        val cases = root.getAsJsonArray("cases")
        assertTrue(cases.size() >= EXPECTED_RESUME_CASES)
        cases.forEach { elem ->
            val caseObj = elem.asJsonObject
            val cp = caseObj.getAsJsonObject("checkpoint")
            val priorCount = cp.get("priorSegmentsCount").asInt
            val startIndex = cp.get("startSegmentIndex").asLong
            val expectedOffset = cp.get("resumeSealedOffset").asLong

            val reqEnv = DeviceExchangeEnvelope.decode(caseObj.getAsJsonObject("request").toString())
            assertEquals(DeviceExchangeEnvelope.TYPE_FILE_GET, reqEnv.type)
            assertEquals(expectedOffset, reqEnv.long(DeviceExchangeEnvelope.KEY_OFFSET))

            val respEnv = DeviceExchangeEnvelope.decode(caseObj.getAsJsonObject("response").toString())
            val header = ExchangeFileTransferCodec.parseFileData(respEnv)
            assertNotNull(header)
            assertEquals(expectedOffset, requireNotNull(header).offset)
            assertEquals(transfer.get("totalSealedSize").asLong, header.size)

            val rawBytes = Base64.decode(caseObj.get("rawBytesBase64").asString)
            assertEquals(caseObj.get("rawBytesLength").asInt, rawBytes.size)
            assertEquals(caseObj.get("rawBytesSha256").asString, sha256(rawBytes))

            val decrypted = ByteArrayOutputStream()
            val sliceLen = E2eSegmentStream.openFromSegment(
                input = ByteArrayInputStream(rawBytes),
                output = decrypted,
                valueKey = fileValueKey,
                allowEmpty = true,
                startSegmentIndex = startIndex,
            )
            assertEquals(caseObj.get("expectedDecryptedSliceLength").asLong, sliceLen)
            assertEquals(caseObj.get("expectedDecryptedSliceSha256").asString, sha256(decrypted.toByteArray()))

            if (caseObj.has("wrongStartNonceExpectation")) {
                val failed = runCatching {
                    E2eSegmentStream.openFromSegment(
                        input = ByteArrayInputStream(rawBytes),
                        output = ByteArrayOutputStream(),
                        valueKey = fileValueKey,
                        allowEmpty = true,
                        startSegmentIndex = 0L,
                    )
                }.exceptionOrNull()
                assertTrue(failed is E2eSegmentException)
            }

            val assembled = ByteArrayOutputStream()
            for (i in 0 until priorCount) {
                assembled.write(priorSegments[i])
            }
            assembled.write(decrypted.toByteArray())
            verifyWholeFiles(assembled.toByteArray(), caseObj.getAsJsonArray("expectedWholeFiles"))
        }
    }

    @Test
    fun `02 and 03 reject off-border, negative, past-end, and equal-to-size offsets`() {
        val offBorder = loadVector("02-offset-not-on-border.json")
        offBorder.getAsJsonArray("cases").forEach { elem ->
            val caseObj = elem.asJsonObject
            val req = caseObj.getAsJsonObject("request")
            val offset = req.get("offset").asLong
            if (offset < 0L) {
                val badData = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_DATA) {
                    addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, req.get("transferId").asString)
                    addProperty(DeviceExchangeEnvelope.KEY_SIZE, FIXTURE_SEALED_SIZE)
                    addProperty(DeviceExchangeEnvelope.KEY_OFFSET, offset)
                    add(DeviceExchangeEnvelope.KEY_BOX, JsonObject())
                }
                assertNull(ExchangeFileTransferCodec.parseFileData(badData))
            } else {
                assertFalse(ExchangeFileTransferCodec.isValidResumeOffset(offset, FIXTURE_SEALED_SIZE))
            }
        }

        val pastEnd = loadVector("03-offset-past-end.json")
        pastEnd.getAsJsonArray("cases").forEach { elem ->
            val caseObj = elem.asJsonObject
            val size = caseObj.get("storedSealedSize").asLong
            val offset = caseObj.getAsJsonObject("request").get("offset").asLong
            assertFalse(ExchangeFileTransferCodec.isValidResumeOffset(offset, size))
        }
    }

    @Test
    fun `04 old server omitting file-data offset decrypts from segment 0 and verifies whole files`() {
        val fixture = loadVector("00-transfer-fixture.json")
        val transfer = fixture.getAsJsonObject("transfer")
        val fileValueKey = E2eBytes.fromHex(transfer.get("fileValueKeyHex").asString)

        val root = loadVector("04-old-server-ignores-offset.json")
        val features = root.getAsJsonArray("welcomeFeatures").map(JsonElement::getAsString)
        assertFalse(DeviceExchangeAccountEntry.FEATURE_FILE_RESUME in features)

        val respEnv = DeviceExchangeEnvelope.decode(root.getAsJsonObject("response").toString())
        val header = ExchangeFileTransferCodec.parseFileData(respEnv)
        assertNotNull(header)
        assertNull(requireNotNull(header).offset)
        val servedOffset = header.offset ?: 0L
        assertEquals(0L, servedOffset)

        val rawBytes = Base64.decode(root.get("rawBytesBase64").asString)
        assertEquals(root.get("rawBytesLength").asInt, rawBytes.size)
        assertEquals(root.get("rawBytesSha256").asString, sha256(rawBytes))

        val decrypted = ByteArrayOutputStream()
        val clearLen = E2eSegmentStream.openFromSegment(
            input = ByteArrayInputStream(rawBytes),
            output = decrypted,
            valueKey = fileValueKey,
            allowEmpty = true,
            startSegmentIndex = servedOffset / E2eSegmentStream.SEALED_SEGMENT_SIZE,
        )
        val expected = root.getAsJsonObject("expectedReceiverBehavior")
        assertEquals(expected.get("totalDecryptedClearLength").asLong, clearLen)
        verifyWholeFiles(decrypted.toByteArray(), expected.getAsJsonArray("expectedWholeFiles"))
    }

    private fun openFixtureBox(root: JsonObject): ExchangeFileBoxOpen.Opened {
        val devices = root.getAsJsonArray("devices").map(JsonElement::getAsJsonObject)
        val sender = devices.first { it.get("label").asString == "sender-pc" }
        val receiver = devices.first { it.get("label").asString == "receiver-phone" }
        val senderId = sender.get("deviceId").asString
        val senderPub = E2eBytes.fromB64url(sender.getAsJsonObject("e2eKey").get("kem").asString)
        val receiverId = receiver.get("deviceId").asString
        val receiverPriv = E2eBytes.fromHex(receiver.get("privateKey").asString)
        val self = E2eSelf(receiverId, E2eDeviceKey.fromPrivate(receiverPriv))
        val keys = ExchangeClipboardKeys(
            self = self,
            recipients = emptyList(),
            trust = { from, key -> from == senderId && key.contentEquals(senderPub) },
        )
        val transfer = root.getAsJsonObject("transfer")
        val opened = ExchangeFileTransferCodec.openBox(
            box = transfer.getAsJsonObject("box"),
            wireTransferId = transfer.get("transferId").asString,
            wireSize = transfer.get("totalSealedSize").asLong,
            expectedSourceDeviceId = senderId,
            keys = keys,
        )
        assertTrue(opened is ExchangeFileBoxOpen.Opened)
        return opened as ExchangeFileBoxOpen.Opened
    }

    private fun verifyWholeFiles(assembled: ByteArray, expectedFiles: com.google.gson.JsonArray) {
        var cursor = 0
        expectedFiles.forEach { elem ->
            val spec = elem.asJsonObject
            val size = spec.get("size").asInt
            val slice = assembled.copyOfRange(cursor, cursor + size)
            assertEquals(spec.get("sha256").asString, sha256(slice))
            cursor += size
        }
        assertEquals(assembled.size, cursor)
    }

    private fun loadVector(fileName: String): JsonObject {
        val stream = javaClass.classLoader?.getResourceAsStream("device-exchange/file-resume-v1/$fileName")
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: File("src/test/resources/device-exchange/file-resume-v1/$fileName").readText(Charsets.UTF_8)
        return JsonParser.parseString(text).asJsonObject
    }

    private fun sha256(bytes: ByteArray): String =
        E2eBytes.hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        const val EXPECTED_RESUME_CASES = 2
        const val FIXTURE_SEALED_SIZE = 132_144L
    }
}
