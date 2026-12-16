package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentStream
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Replays the generated rung-2 `-files` vectors produced by `fms-lite:FMSWIN-0801` when present under
 * `$env:FMS_CONTRACTS_ROOT` (`DEVICE-EXCHANGE` 1.36 item HZ). Skipped while those vectors are not yet
 * published in the shared contracts catalog.
 */
class ExchangeFileTransferVectorsTest {

    @Test
    fun `replays generated -files vectors when present in contracts catalog`() {
        val dir = locateVectorsDir()
        assumeTrue("fms-lite -files vectors are not yet published in FMS_CONTRACTS_ROOT", dir != null)
        val jsonFiles = requireNotNull(dir).listFiles { file -> file.isFile && file.extension == "json" }.orEmpty()
        assertTrue("expected vector json files in ${dir.path}", jsonFiles.isNotEmpty())
        jsonFiles.forEach { file ->
            val root = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
            replayTranscripts(root)
            replaySealedCase(root)
        }
    }

    private fun replayTranscripts(root: com.google.gson.JsonObject) {
        val transcripts = root.get("transcripts")?.takeIf(JsonElement::isJsonArray)?.asJsonArray ?: return
        transcripts.forEach { elem ->
            val steps = elem.asJsonObject.get("steps")?.takeIf(JsonElement::isJsonArray)?.asJsonArray ?: return@forEach
            steps.forEach { step ->
                val raw = step.asJsonObject.get("json")?.takeIf(JsonElement::isJsonPrimitive)?.asString
                if (raw != null) {
                    val envelope = DeviceExchangeEnvelope.decode(raw)
                    assertTrue("unknown frame type ${envelope.type}", envelope.isKnown)
                    if (envelope.type == DeviceExchangeEnvelope.TYPE_FILE_QUEUE) {
                        assertTrue(ExchangeFileTransferCodec.parseQueue(envelope) != null)
                    } else if (envelope.type == DeviceExchangeEnvelope.TYPE_FILE_DATA) {
                        assertTrue(ExchangeFileTransferCodec.parseFileData(envelope) != null)
                    }
                }
            }
        }
    }

    private fun replaySealedCase(root: com.google.gson.JsonObject) {
        val receiverPriv = stringOf(root, "receiverPrivateHex")
        val senderPub = stringOf(root, "senderPublicHex")
        val senderId = stringOf(root, "sourceDeviceId")
        val receiverId = stringOf(root, "targetDeviceId")
        val transferId = stringOf(root, "transferId")
        val box = root.get("box")?.takeIf(JsonElement::isJsonObject)?.asJsonObject
        val sealedB64 = stringOf(root, "sealedBytesB64")
        val allPresent = receiverPriv != null && senderPub != null && senderId != null &&
            receiverId != null && transferId != null && box != null && sealedB64 != null
        if (!allPresent) return

        val self = E2eSelf(
            requireNotNull(receiverId),
            E2eDeviceKey.fromPrivate(E2eBytes.fromHex(requireNotNull(receiverPriv))),
        )
        val senderKey = E2eBytes.fromHex(requireNotNull(senderPub))
        val expectedSender = requireNotNull(senderId)
        val keys = ExchangeClipboardKeys(
            self,
            emptyList(),
            trust = { from, key -> from == expectedSender && key.contentEquals(senderKey) },
        )
        val sealedBytes = E2eBytes.fromB64url(requireNotNull(sealedB64))
        val opened = ExchangeFileTransferCodec.openBox(
            box = requireNotNull(box),
            wireTransferId = requireNotNull(transferId),
            wireSize = sealedBytes.size.toLong(),
            expectedSourceDeviceId = expectedSender,
            keys = keys,
        )
        assertTrue(opened is ExchangeFileBoxOpen.Opened)
        val openedBox = opened as ExchangeFileBoxOpen.Opened
        val out = ByteArrayOutputStream()
        val clearLen = E2eSegmentStream.open(
            input = ByteArrayInputStream(sealedBytes),
            output = out,
            valueKey = E2eSegmentStream.fileValueKey(openedBox.contentKey),
            allowEmpty = true,
        )
        assertEquals(openedBox.manifest.totalClearSize, clearLen)
    }

    private fun stringOf(root: com.google.gson.JsonObject, key: String): String? =
        root.get(key)?.takeIf(JsonElement::isJsonPrimitive)?.asString

    private fun locateVectorsDir(): File? {
        val root = System.getenv("FMS_CONTRACTS_ROOT")?.takeIf(String::isNotBlank)?.let(::File) ?: return null
        val candidates = listOf(
            File(root, "device-exchange/proposed-vectors/device-file-transfer-2026-12-13"),
            File(root, "device-exchange/vectors/device-file-transfer-2026-12-13"),
        )
        return candidates.firstOrNull { it.isDirectory }
    }
}
