package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eOpenFailure
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentStream
import com.sza.fastmediasorter.data.transfer.IncomingTransferFileStore
import java.security.MessageDigest

/** One unacknowledged incoming file transfer record from `file-queue` (1.36 item HV). */
data class ExchangePendingFileTransfer(
    val transferId: String,
    val size: Long,
    val storedAt: String?,
    val sourceDeviceId: String,
    val box: JsonObject,
)

/** One page of `file-queue` (1.36 item HV). */
data class ExchangeFileQueuePage(
    val records: List<ExchangePendingFileTransfer>,
    val more: Boolean,
)

/** One `file-data` envelope header preceding raw sealed bytes (1.36 item HV, 1.45 item JC). */
data class ExchangeFileDataHeader(
    val transferId: String,
    val size: Long,
    val box: JsonObject,
    val offset: Long? = null,
)

/** One validated file entry inside a sealed `file:<transferId>` box payload (1.36 item HU). */
data class ExchangeFileManifestEntry(
    val name: String,
    val size: Long,
    val sha256: String,
    val mimeType: String,
)

/** Validated clear payload of a sealed `file:<transferId>` box (1.36 items HU & HX). */
data class ExchangeFileManifest(
    val transferId: String,
    val createdAtEpochMs: Long,
    val files: List<ExchangeFileManifestEntry>,
    val totalClearSize: Long,
)

enum class FileBoxOpenFailure {
    MISSING_KEY,
    UNTRUSTED_SENDER,
    SENDER_MISMATCH,
    NOT_ADDRESSED,
    MALFORMED_BOX,
    INVALID_MANIFEST,
    SIZE_MISMATCH,
}

sealed interface ExchangeFileBoxOpen {
    class Opened(
        val manifest: ExchangeFileManifest,
        val contentKey: ByteArray,
        val fromDeviceId: String,
        val fromKey: ByteArray,
    ) : ExchangeFileBoxOpen

    data class Failed(val reason: FileBoxOpenFailure) : ExchangeFileBoxOpen
}

/**
 * Parses and validates `DEVICE-EXCHANGE` 1.36 file-transfer wire envelopes and `file:<transferId>` sealed boxes
 * (items HT-HX).
 */
object ExchangeFileTransferCodec {

    private const val FORMAT_VERSION = 1
    private const val TRANSFER_ID_LENGTH = 22
    private const val MAX_FILES_PER_TRANSFER = 100
    private const val SHA256_HEX_LENGTH = 64
    private const val MAX_MIME_UTF8_BYTES = 127
    private const val LOG_TAG_HEX_CHARS = 8
    private const val SHA_256 = "SHA-256"

    private const val KEY_FORMAT_VERSION = "formatVersion"
    private const val KEY_CREATED_AT_EPOCH_MS = "createdAtEpochMs"
    private const val KEY_FILES = "files"
    private const val KEY_NAME = "name"
    private const val KEY_SHA256 = "sha256"
    private const val KEY_MIME_TYPE = "mimeType"

    private val TRANSFER_ID_PATTERN = Regex("[A-Za-z0-9_-]{$TRANSFER_ID_LENGTH}")
    private val SHA256_HEX_PATTERN = Regex("[0-9a-f]{$SHA256_HEX_LENGTH}")
    private val MIME_PATTERN = Regex("[^/\\s]+/[^/\\s]+")
    private val NON_NEGATIVE_INT_PATTERN = Regex("[0-9]+")

    fun isValidTransferId(transferId: String?): Boolean =
        transferId != null && TRANSFER_ID_PATTERN.matches(transferId)

    fun isSafeFileName(name: String?): Boolean =
        name != null && IncomingTransferFileStore.isSafeExchangeBaseName(name)

    fun isValidSha256(hex: String?): Boolean =
        hex != null && SHA256_HEX_PATTERN.matches(hex)

    fun isValidMimeType(mimeType: String?): Boolean =
        mimeType != null &&
            mimeType.toByteArray(Charsets.UTF_8).size <= MAX_MIME_UTF8_BYTES &&
            MIME_PATTERN.matches(mimeType)

    /** Item HW: server and client logs name `transferId` only by the first 8 hex characters of its SHA-256. */
    fun shortTransferTag(transferId: String): String {
        val digest = MessageDigest.getInstance(SHA_256).digest(transferId.toByteArray(Charsets.UTF_8))
        return E2eBytes.hex(digest).take(LOG_TAG_HEX_CHARS)
    }

    fun parseQueue(envelope: DeviceExchangeEnvelope): ExchangeFileQueuePage? {
        val recordsArray = envelope.takeIf { it.type == DeviceExchangeEnvelope.TYPE_FILE_QUEUE }
            ?.members?.get(DeviceExchangeEnvelope.KEY_RECORDS)
            ?.takeIf(JsonElement::isJsonArray)?.asJsonArray
            ?: return null
        val records = recordsArray.mapNotNull { elem ->
            elem.takeIf(JsonElement::isJsonObject)?.asJsonObject?.let(::parsePendingRecord)
        }
        val more = envelope.boolean(DeviceExchangeEnvelope.KEY_MORE) ?: false
        return ExchangeFileQueuePage(records = records, more = more)
    }

    /** True when [offset] sits on a non-zero sealed segment border strictly inside [totalSealedSize] (item JC). */
    fun isValidResumeOffset(offset: Long, totalSealedSize: Long): Boolean =
        offset > 0L &&
            offset < totalSealedSize &&
            offset % E2eSegmentStream.SEALED_SEGMENT_SIZE == 0L

    fun parseFileData(envelope: DeviceExchangeEnvelope): ExchangeFileDataHeader? {
        val transferId = envelope.takeIf { it.type == DeviceExchangeEnvelope.TYPE_FILE_DATA }
            ?.string(DeviceExchangeEnvelope.KEY_TRANSFER_ID)?.takeIf(::isValidTransferId)
        val size = longOf(envelope.members, DeviceExchangeEnvelope.KEY_SIZE)
            ?.takeIf { it >= E2eSegmentStream.fileSealedSize(0L) }
        val box = envelope.obj(DeviceExchangeEnvelope.KEY_BOX)
        val hasOffset = envelope.members.has(DeviceExchangeEnvelope.KEY_OFFSET)
        val offset = if (hasOffset) nonNegativeIntOf(envelope.members, DeviceExchangeEnvelope.KEY_OFFSET) else null
        val offsetValid = !hasOffset || (offset != null && size != null && offset < size)
        val headerPresent = transferId != null && size != null && box != null
        return if (headerPresent && offsetValid) {
            ExchangeFileDataHeader(transferId = transferId, size = size, box = box, offset = offset)
        } else {
            null
        }
    }

    fun parseFileOkStoredAt(envelope: DeviceExchangeEnvelope): String? =
        envelope.takeIf { it.type == DeviceExchangeEnvelope.TYPE_FILE_OK }
            ?.string(DeviceExchangeEnvelope.KEY_STORED_AT)

    fun parseArrivedCount(envelope: DeviceExchangeEnvelope): Int? =
        envelope.takeIf { it.type == DeviceExchangeEnvelope.TYPE_FILE_ARRIVED }
            ?.int(DeviceExchangeEnvelope.KEY_COUNT)?.takeIf { it >= 0 }

    /**
     * Opens [box] in context `file:<wireTransferId>`, verifies sender identity and trusted key (item DG),
     * validates every manifest field (item HU), and verifies [wireSize] equals `fileSealedSize(totalClearSize)`.
     */
    fun openBox(
        box: JsonObject,
        wireTransferId: String,
        wireSize: Long,
        expectedSourceDeviceId: String?,
        keys: ExchangeClipboardKeys?,
    ): ExchangeFileBoxOpen {
        val self = keys?.self
        return when {
            !isValidTransferId(wireTransferId) -> ExchangeFileBoxOpen.Failed(FileBoxOpenFailure.MALFORMED_BOX)
            self == null -> ExchangeFileBoxOpen.Failed(FileBoxOpenFailure.MISSING_KEY)
            else -> when (
                val opened = E2eSealedBox.open(
                    box = box,
                    expectedContext = E2eSealedBox.fileContext(wireTransferId),
                    self = self,
                    trusts = { from, fromKey ->
                        if (from == self.deviceId) {
                            E2eBytes.constantTimeEquals(fromKey, self.key.pair.publicKey)
                        } else {
                            keys.trusts(from, fromKey)
                        }
                    },
                )
            ) {
                is E2eOpenResult.Failed -> ExchangeFileBoxOpen.Failed(mapOpenFailure(opened.reason))
                is E2eOpenResult.Opened -> validateOpenedBox(opened, wireTransferId, wireSize, expectedSourceDeviceId)
            }
        }
    }

    private fun validateOpenedBox(
        opened: E2eOpenResult.Opened,
        wireTransferId: String,
        wireSize: Long,
        expectedSourceDeviceId: String?,
    ): ExchangeFileBoxOpen {
        val senderValid = expectedSourceDeviceId == null || opened.from == expectedSourceDeviceId
        val manifest = if (senderValid) parseManifest(opened.payload, wireTransferId) else null
        val expectedWireSize = manifest?.let {
            runCatching { E2eSegmentStream.fileSealedSize(it.totalClearSize) }.getOrNull()
        }
        return when {
            !senderValid -> ExchangeFileBoxOpen.Failed(FileBoxOpenFailure.SENDER_MISMATCH)
            manifest == null -> ExchangeFileBoxOpen.Failed(FileBoxOpenFailure.INVALID_MANIFEST)
            expectedWireSize != wireSize -> ExchangeFileBoxOpen.Failed(FileBoxOpenFailure.SIZE_MISMATCH)
            else -> ExchangeFileBoxOpen.Opened(
                manifest = manifest,
                contentKey = opened.contentKey,
                fromDeviceId = opened.from,
                fromKey = opened.fromKey,
            )
        }
    }

    internal fun parseManifest(payload: JsonObject, expectedTransferId: String): ExchangeFileManifest? {
        val version = intOf(payload, KEY_FORMAT_VERSION)
        val transferId = stringOf(payload, DeviceExchangeEnvelope.KEY_TRANSFER_ID)
        val createdAt = longOf(payload, KEY_CREATED_AT_EPOCH_MS)
        val array = payload.get(KEY_FILES)?.takeIf(JsonElement::isJsonArray)?.asJsonArray
        val headerValid = version == FORMAT_VERSION &&
            transferId == expectedTransferId &&
            createdAt != null &&
            array != null &&
            array.size() in 1..MAX_FILES_PER_TRANSFER
        val entries = if (headerValid) {
            array.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject?.let(::parseManifestEntry) }
        } else {
            emptyList()
        }
        val total = if (headerValid && entries.size == array.size()) sumSizes(entries) else null
        return if (createdAt != null && total != null) {
            ExchangeFileManifest(
                transferId = expectedTransferId,
                createdAtEpochMs = createdAt,
                files = entries,
                totalClearSize = total,
            )
        } else {
            null
        }
    }

    private fun sumSizes(entries: List<ExchangeFileManifestEntry>): Long? {
        var total = 0L
        for (entry in entries) {
            if (total > Long.MAX_VALUE - entry.size) return null
            total += entry.size
        }
        return total
    }

    private fun parseManifestEntry(obj: JsonObject): ExchangeFileManifestEntry? {
        val name = stringOf(obj, KEY_NAME)?.takeIf(::isSafeFileName)
        val size = longOf(obj, DeviceExchangeEnvelope.KEY_SIZE)?.takeIf { it >= 0L }
        val sha256 = stringOf(obj, KEY_SHA256)?.takeIf(::isValidSha256)
        val mime = stringOf(obj, KEY_MIME_TYPE)?.takeIf(::isValidMimeType)
        val metadata = if (sha256 != null && mime != null) sha256 to mime else null
        return if (name != null && size != null && metadata != null) {
            ExchangeFileManifestEntry(name = name, size = size, sha256 = metadata.first, mimeType = metadata.second)
        } else {
            null
        }
    }

    private fun parsePendingRecord(obj: JsonObject): ExchangePendingFileTransfer? {
        val transferId = stringOf(obj, DeviceExchangeEnvelope.KEY_TRANSFER_ID)?.takeIf(::isValidTransferId)
        val size = longOf(obj, DeviceExchangeEnvelope.KEY_SIZE)
            ?.takeIf { it >= E2eSegmentStream.fileSealedSize(0L) }
        val sourceDeviceId = stringOf(obj, DeviceExchangeEnvelope.KEY_SOURCE_DEVICE_ID)
            ?.takeIf(String::isNotBlank)
        val box = obj.get(DeviceExchangeEnvelope.KEY_BOX)?.takeIf(JsonElement::isJsonObject)?.asJsonObject
        val sourceAndBox = if (sourceDeviceId != null && box != null) sourceDeviceId to box else null
        return if (transferId != null && size != null && sourceAndBox != null) {
            ExchangePendingFileTransfer(
                transferId = transferId,
                size = size,
                storedAt = stringOf(obj, DeviceExchangeEnvelope.KEY_STORED_AT),
                sourceDeviceId = sourceAndBox.first,
                box = sourceAndBox.second,
            )
        } else {
            null
        }
    }

    private fun mapOpenFailure(reason: E2eOpenFailure): FileBoxOpenFailure = when (reason) {
        E2eOpenFailure.UNTRUSTED_SENDER -> FileBoxOpenFailure.UNTRUSTED_SENDER
        E2eOpenFailure.NO_ENTRY -> FileBoxOpenFailure.NOT_ADDRESSED
        E2eOpenFailure.MALFORMED, E2eOpenFailure.UNKNOWN_VERSION, E2eOpenFailure.BAD_TAG ->
            FileBoxOpenFailure.MALFORMED_BOX
    }

    private fun stringOf(obj: JsonObject, key: String): String? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun intOf(obj: JsonObject, key: String): Int? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()

    private fun longOf(obj: JsonObject, key: String): Long? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toLongOrNull()

    private fun nonNegativeIntOf(obj: JsonObject, key: String): Long? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asString
            ?.takeIf(NON_NEGATIVE_INT_PATTERN::matches)
            ?.toLongOrNull()
}
