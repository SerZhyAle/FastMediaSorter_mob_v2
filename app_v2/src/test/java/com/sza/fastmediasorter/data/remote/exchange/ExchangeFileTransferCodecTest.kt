package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentException
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentStream
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class ExchangeFileTransferCodecTest {

    private val senderKey = E2eDeviceKey.generate()
    private val receiverKey = E2eDeviceKey.generate()
    private val sender = E2eSelf(SENDER_ID, senderKey)
    private val receiver = E2eSelf(RECEIVER_ID, receiverKey)
    private val receiverKeys = ExchangeClipboardKeys(
        self = receiver,
        recipients = listOf(E2eRecipient(SENDER_ID, senderKey.publicKey)),
        trust = { from, fromKey -> from == SENDER_ID && fromKey.contentEquals(senderKey.publicKey) },
    )

    @Test
    fun `zero-byte transfer seals into a single 16-byte GCM tag and opens cleanly`() {
        val valueKey = E2eSegmentStream.fileValueKey(ByteArray(KEY_BYTES) { it.toByte() })
        val sealed = ByteArrayOutputStream()
        val clearCount = E2eSegmentStream.sealFile(ByteArrayInputStream(ByteArray(0)), sealed, valueKey)

        assertEquals(0L, clearCount)
        assertEquals(E2eSegmentStream.fileSealedSize(0L), sealed.size().toLong())

        val reopened = ByteArrayOutputStream()
        val openedCount = E2eSegmentStream.open(
            input = ByteArrayInputStream(sealed.toByteArray()),
            output = reopened,
            valueKey = valueKey,
            allowEmpty = true,
        )
        assertEquals(0L, openedCount)
        assertEquals(0, reopened.size())
    }

    @Test
    fun `multi-segment transfer seals and opens across 64 KiB boundary`() {
        val payload = ByteArray(MULTI_SEGMENT_BYTES) { (it % BYTE_MOD).toByte() }
        val valueKey = E2eSegmentStream.fileValueKey(ByteArray(KEY_BYTES) { (it + 1).toByte() })
        val sealed = ByteArrayOutputStream()
        E2eSegmentStream.sealFile(ByteArrayInputStream(payload), sealed, valueKey)

        assertEquals(E2eSegmentStream.fileSealedSize(payload.size.toLong()), sealed.size().toLong())

        val reopened = ByteArrayOutputStream()
        val openedCount = E2eSegmentStream.open(
            input = ByteArrayInputStream(sealed.toByteArray()),
            output = reopened,
            valueKey = valueKey,
            allowEmpty = true,
        )
        assertEquals(payload.size.toLong(), openedCount)
        assertArrayEquals(payload, reopened.toByteArray())
    }

    @Test(expected = E2eSegmentException::class)
    fun `tampered segment byte is rejected`() {
        val payload = "hello world".toByteArray(Charsets.UTF_8)
        val valueKey = E2eSegmentStream.fileValueKey(ByteArray(KEY_BYTES) { 2 })
        val sealed = ByteArrayOutputStream().also {
            E2eSegmentStream.sealFile(ByteArrayInputStream(payload), it, valueKey)
        }.toByteArray()
        sealed[0] = (sealed[0].toInt() xor 1).toByte()

        E2eSegmentStream.open(
            input = ByteArrayInputStream(sealed),
            output = ByteArrayOutputStream(),
            valueKey = valueKey,
            allowEmpty = true,
        )
    }

    @Test
    fun `box context mismatch and sender mismatch fail verification`() {
        val bytes = "abc".toByteArray()
        val payload = boxPayload(TRANSFER_ID, listOf(FileSpec("a.txt", bytes)))
        val box = E2eSealedBox.seal(
            payload = payload,
            context = E2eSealedBox.fileContext(TRANSFER_ID),
            sender = sender,
            recipients = listOf(E2eRecipient(RECEIVER_ID, receiverKey.publicKey)),
        )
        val wireSize = E2eSegmentStream.fileSealedSize(bytes.size.toLong())

        val wrongContext = ExchangeFileTransferCodec.openBox(
            box = box,
            wireTransferId = OTHER_TRANSFER_ID,
            wireSize = wireSize,
            expectedSourceDeviceId = SENDER_ID,
            keys = receiverKeys,
        )
        assertTrue(wrongContext is ExchangeFileBoxOpen.Failed)

        val wrongSender = ExchangeFileTransferCodec.openBox(
            box = box,
            wireTransferId = TRANSFER_ID,
            wireSize = wireSize,
            expectedSourceDeviceId = OTHER_SENDER_ID,
            keys = receiverKeys,
        )
        assertEquals(ExchangeFileBoxOpen.Failed(FileBoxOpenFailure.SENDER_MISMATCH), wrongSender)
    }

    @Test
    fun `untrusted sender key fails while self-send opens cleanly`() {
        val bytes = "self".toByteArray()
        val payload = boxPayload(TRANSFER_ID, listOf(FileSpec("manifest.json", bytes)))
        val selfBox = E2eSealedBox.seal(
            payload = payload,
            context = E2eSealedBox.fileContext(TRANSFER_ID),
            sender = receiver,
            recipients = listOf(E2eRecipient(RECEIVER_ID, receiverKey.publicKey)),
        )
        val untrustedKeys = ExchangeClipboardKeys(receiver, emptyList(), trust = { _, _ -> false })
        val selfResult = ExchangeFileTransferCodec.openBox(
            box = selfBox,
            wireTransferId = TRANSFER_ID,
            wireSize = E2eSegmentStream.fileSealedSize(bytes.size.toLong()),
            expectedSourceDeviceId = RECEIVER_ID,
            keys = untrustedKeys,
        )
        assertTrue(selfResult is ExchangeFileBoxOpen.Opened)

        val foreignBox = E2eSealedBox.seal(
            payload = payload,
            context = E2eSealedBox.fileContext(TRANSFER_ID),
            sender = sender,
            recipients = listOf(E2eRecipient(RECEIVER_ID, receiverKey.publicKey)),
        )
        val untrustedResult = ExchangeFileTransferCodec.openBox(
            box = foreignBox,
            wireTransferId = TRANSFER_ID,
            wireSize = E2eSegmentStream.fileSealedSize(bytes.size.toLong()),
            expectedSourceDeviceId = SENDER_ID,
            keys = untrustedKeys,
        )
        assertEquals(ExchangeFileBoxOpen.Failed(FileBoxOpenFailure.UNTRUSTED_SENDER), untrustedResult)
    }

    @Test
    fun `manifest validation checks safe names, sha256, mimeType, and shortTransferTag`() {
        assertTrue(ExchangeFileTransferCodec.isSafeFileName("manifest.json"))
        assertTrue(ExchangeFileTransferCodec.isSafeFileName("photo.jpg"))
        assertFalse(ExchangeFileTransferCodec.isSafeFileName(".."))
        assertFalse(ExchangeFileTransferCodec.isSafeFileName("."))
        assertFalse(ExchangeFileTransferCodec.isSafeFileName("dir/file.txt"))
        assertFalse(ExchangeFileTransferCodec.isSafeFileName("dir\\file.txt"))
        assertFalse(ExchangeFileTransferCodec.isSafeFileName("bad\u0000name"))
        assertFalse(ExchangeFileTransferCodec.isSafeFileName("a".repeat(OVER_MAX_NAME_BYTES)))

        assertTrue(ExchangeFileTransferCodec.isValidMimeType("image/jpeg"))
        assertFalse(ExchangeFileTransferCodec.isValidMimeType("invalid"))
        assertTrue(ExchangeFileTransferCodec.isValidSha256("a".repeat(SHA256_LEN)))
        assertFalse(ExchangeFileTransferCodec.isValidSha256("A".repeat(SHA256_LEN)))

        assertEquals(LOG_TAG_LEN, ExchangeFileTransferCodec.shortTransferTag(TRANSFER_ID).length)

        val badManifest = boxPayload(TRANSFER_ID, listOf(FileSpec("../escape.txt", "x".toByteArray())))
        assertNull(ExchangeFileTransferCodec.parseManifest(badManifest, TRANSFER_ID))
    }

    @Test
    fun `parseFileData handles optional offset strictly and checks border alignment`() {
        val absent = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_DATA) {
            addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, TRANSFER_ID)
            addProperty(DeviceExchangeEnvelope.KEY_SIZE, TWO_SEGMENT_SEALED_SIZE)
            add(DeviceExchangeEnvelope.KEY_BOX, JsonObject())
        }
        assertNull(requireNotNull(ExchangeFileTransferCodec.parseFileData(absent)).offset)

        val valid = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_DATA) {
            addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, TRANSFER_ID)
            addProperty(DeviceExchangeEnvelope.KEY_SIZE, TWO_SEGMENT_SEALED_SIZE)
            addProperty(DeviceExchangeEnvelope.KEY_OFFSET, E2eSegmentStream.SEALED_SEGMENT_SIZE.toLong())
            add(DeviceExchangeEnvelope.KEY_BOX, JsonObject())
        }
        assertEquals(
            E2eSegmentStream.SEALED_SEGMENT_SIZE.toLong(),
            requireNotNull(ExchangeFileTransferCodec.parseFileData(valid)).offset,
        )

        val negative = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_DATA) {
            addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, TRANSFER_ID)
            addProperty(DeviceExchangeEnvelope.KEY_SIZE, TWO_SEGMENT_SEALED_SIZE)
            addProperty(DeviceExchangeEnvelope.KEY_OFFSET, -1L)
            add(DeviceExchangeEnvelope.KEY_BOX, JsonObject())
        }
        assertNull(ExchangeFileTransferCodec.parseFileData(negative))

        val equalToSize = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_DATA) {
            addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, TRANSFER_ID)
            addProperty(DeviceExchangeEnvelope.KEY_SIZE, E2eSegmentStream.SEALED_SEGMENT_SIZE.toLong())
            addProperty(DeviceExchangeEnvelope.KEY_OFFSET, E2eSegmentStream.SEALED_SEGMENT_SIZE.toLong())
            add(DeviceExchangeEnvelope.KEY_BOX, JsonObject())
        }
        assertNull(ExchangeFileTransferCodec.parseFileData(equalToSize))

        val stringOffset = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_DATA) {
            addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, TRANSFER_ID)
            addProperty(DeviceExchangeEnvelope.KEY_SIZE, TWO_SEGMENT_SEALED_SIZE)
            addProperty(DeviceExchangeEnvelope.KEY_OFFSET, "65552")
            add(DeviceExchangeEnvelope.KEY_BOX, JsonObject())
        }
        assertNull(ExchangeFileTransferCodec.parseFileData(stringOffset))

        assertTrue(
            ExchangeFileTransferCodec.isValidResumeOffset(
                E2eSegmentStream.SEALED_SEGMENT_SIZE.toLong(),
                TWO_SEGMENT_SEALED_SIZE,
            )
        )
        assertFalse(
            ExchangeFileTransferCodec.isValidResumeOffset(
                E2eSegmentStream.SEGMENT_SIZE.toLong(),
                TWO_SEGMENT_SEALED_SIZE,
            )
        )
        assertFalse(ExchangeFileTransferCodec.isValidResumeOffset(0L, TWO_SEGMENT_SEALED_SIZE))
        assertFalse(ExchangeFileTransferCodec.isValidResumeOffset(TWO_SEGMENT_SEALED_SIZE, TWO_SEGMENT_SEALED_SIZE))
    }

    private class FileSpec(val name: String, val bytes: ByteArray)

    private fun boxPayload(transferId: String, files: List<FileSpec>): JsonObject = JsonObject().apply {
        addProperty("formatVersion", 1)
        addProperty("transferId", transferId)
        addProperty("createdAtEpochMs", EPOCH_MS)
        add(
            "files",
            JsonArray().apply {
                files.forEach { spec ->
                    add(
                        JsonObject().apply {
                            addProperty("name", spec.name)
                            addProperty("size", spec.bytes.size)
                            addProperty("sha256", sha256(spec.bytes))
                            addProperty("mimeType", "application/octet-stream")
                        }
                    )
                }
            },
        )
    }

    private fun sha256(bytes: ByteArray): String =
        E2eBytes.hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        const val SENDER_ID = "SenderDeviceId00000001"
        const val OTHER_SENDER_ID = "SenderDeviceId00000002"
        const val RECEIVER_ID = "ReceiverDeviceId000001"
        const val TRANSFER_ID = "TransferId000000000001"
        const val OTHER_TRANSFER_ID = "TransferId000000000002"
        const val KEY_BYTES = 32
        const val MULTI_SEGMENT_BYTES = 70_000
        const val BYTE_MOD = 251
        const val OVER_MAX_NAME_BYTES = 256
        const val SHA256_LEN = 64
        const val LOG_TAG_LEN = 8
        const val EPOCH_MS = 1_700_000_000_000L
        const val TWO_SEGMENT_SEALED_SIZE = 132_144L
    }
}
