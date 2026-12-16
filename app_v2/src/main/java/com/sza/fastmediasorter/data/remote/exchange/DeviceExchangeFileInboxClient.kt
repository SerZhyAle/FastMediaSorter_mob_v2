package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDigestInputStream
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentException
import com.sza.fastmediasorter.data.security.e2e.E2eSegmentStream
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import com.sza.fastmediasorter.domain.port.IncomingBatchResult
import com.sza.fastmediasorter.domain.port.IncomingTransferFileSink
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome gate for any file-delivery request before a `file-*` frame is sent (1.36 item HT). */
sealed interface ExchangeFileInboxOutcome<out T> {
    data class Done<T>(val value: T) : ExchangeFileInboxOutcome<T>
    data object NotOffered : ExchangeFileInboxOutcome<Nothing>
    data object Guest : ExchangeFileInboxOutcome<Nothing>
    data object NotSealed : ExchangeFileInboxOutcome<Nothing>
}

sealed interface ExchangeFileListResult {
    data class Queue(
        val records: List<ExchangePendingFileTransfer>,
        val deviceNames: Map<String, String>,
    ) : ExchangeFileListResult

    data class Refused(val reason: String) : ExchangeFileListResult
}

sealed interface ExchangeFileReceiveResult {
    data class Received(
        val transferId: String,
        val sourceDeviceId: String,
        val sourceDeviceName: String?,
        val fileNames: List<String>,
        val placedPaths: List<String>,
    ) : ExchangeFileReceiveResult

    data class Refused(val reason: String) : ExchangeFileReceiveResult
    data class SealedFailed(val reason: String) : ExchangeFileReceiveResult
}

sealed interface ExchangeFileAckResult {
    data class Acknowledged(val transferId: String, val storedAt: String?) : ExchangeFileAckResult
    data class Refused(val reason: String) : ExchangeFileAckResult
}

/**
 * Receiver half of the targeted sealed file-delivery channel (`DEVICE-EXCHANGE` 1.36 items HT to HX).
 * Control requests (`list`, `file-list`, `file-ack`) run on a control stream; `file-get` always opens
 * its own dedicated data stream so `list` and data never share a TLS stream (item HV).
 */
@Singleton
class DeviceExchangeFileInboxClient internal constructor(
    private val accounts: DeviceExchangeAccountClient,
    private val liveControl: ExchangeLiveControlAccess = ExchangeLiveControlAccess.NONE,
) {

    @Inject
    constructor(
        accounts: DeviceExchangeAccountClient,
        liveControl: ExchangeLiveControlRouter,
    ) : this(
        accounts = accounts,
        liveControl = liveControl as ExchangeLiveControlAccess,
    )

    /**
     * Lists all pending incoming transfers for this device across all `file-queue` pages and captures
     * the account directory's current trusted keys and device display names.
     */
    suspend fun listPending(
        entry: DeviceExchangeAccountEntry,
        keySource: ExchangeClipboardKeySource,
    ): ExchangeClipboardAnswer<ExchangeFileInboxOutcome<ExchangeFileListResult>> = withControlStream(
        entry
    ) { stream ->
        val directory = listDirectory(stream)
        // Refresh trust state against current directory devices before callers open boxes.
        if (directory != null) {
            keySource.keysFor(directory.devices)
        }
        val names = directory?.devices?.associate { it.deviceId to it.deviceName }.orEmpty()
        val collected = mutableListOf<ExchangePendingFileTransfer>()
        var since = 0
        while (true) {
            val answer = stream.request(
                DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_LIST) {
                    addProperty(DeviceExchangeEnvelope.KEY_SINCE, since)
                },
                QUEUE_ANSWERS,
            )
            when (answer.type) {
                DeviceExchangeEnvelope.TYPE_FILE_QUEUE -> {
                    val page = ExchangeFileTransferCodec.parseQueue(answer)
                        ?: throw DeviceExchangeWireException("malformed file-queue envelope")
                    collected += page.records
                    if (!page.more || page.records.isEmpty()) {
                        return@withControlStream ExchangeFileListResult.Queue(collected, names)
                    }
                    since += page.records.size
                }
                DeviceExchangeEnvelope.TYPE_REFUSED ->
                    return@withControlStream ExchangeFileListResult.Refused(reasonOf(answer))
                else -> throw DeviceExchangeWireException("file-list was not answered with file-queue")
            }
        }
        @Suppress("UNREACHABLE_CODE")
        ExchangeFileListResult.Queue(collected, names)
    }

    /**
     * Fetches one pending transfer via `file-get`, verifies the HPKE Auth box, decrypts all segments into
     * temporary files, verifies every file's exact byte size and SHA-256, and atomically places all files
     * into the incoming folder only after every check succeeds (item HX).
     */
    suspend fun fetchAndPlace(
        entry: DeviceExchangeAccountEntry,
        transferId: String,
        expectedSourceDeviceId: String?,
        keySource: ExchangeClipboardKeySource,
        sink: IncomingTransferFileSink,
        onProgress: (Long) -> Unit = {},
    ): ExchangeClipboardAnswer<ExchangeFileInboxOutcome<ExchangeFileReceiveResult>> {
        var keys: ExchangeClipboardKeys? = null
        var deviceNames: Map<String, String> = emptyMap()
        val listed = withControlStream(entry) { stream ->
            val directory = listDirectory(stream)
            keys = directory?.let { keySource.keysFor(it.devices) }
            deviceNames = directory?.devices?.associate { it.deviceId to it.deviceName }.orEmpty()
        }
        if (listed.result !is ExchangeFileInboxOutcome.Done) {
            @Suppress("UNCHECKED_CAST")
            return listed as ExchangeClipboardAnswer<ExchangeFileInboxOutcome<ExchangeFileReceiveResult>>
        }
        return withFileSession(entry) { session ->
            val requestContext = ReceiveRequest(
                transferId = transferId,
                expectedSourceDeviceId = expectedSourceDeviceId,
                keys = keys,
                deviceNames = deviceNames,
                sink = sink,
                onProgress = onProgress,
            )
            session.send(
                DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_GET) {
                    addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, transferId)
                }
            )
            val answer = awaitAnswer(session, GET_ANSWERS)
            when (answer?.type) {
                DeviceExchangeEnvelope.TYPE_FILE_DATA -> receiveDataEnvelope(session, answer, requestContext)
                DeviceExchangeEnvelope.TYPE_REFUSED -> ExchangeFileReceiveResult.Refused(reasonOf(answer))
                else -> throw DeviceExchangeWireException("file-get was not answered with file-data")
            }
        }
    }

    private suspend fun receiveDataEnvelope(
        session: DeviceExchangeSession,
        answer: DeviceExchangeEnvelope,
        request: ReceiveRequest,
    ): ExchangeFileReceiveResult {
        val header = ExchangeFileTransferCodec.parseFileData(answer)
            ?: throw DeviceExchangeWireException("malformed file-data envelope")
        if (header.transferId != request.transferId) {
            throw DeviceExchangeWireException("file-data transferId mismatch")
        }
        return receiveData(session, header, request)
    }

    /** Sends `file-ack {transferId}` on a control stream after all files are placed on disk. */
    suspend fun ack(
        entry: DeviceExchangeAccountEntry,
        transferId: String,
    ): ExchangeClipboardAnswer<ExchangeFileInboxOutcome<ExchangeFileAckResult>> = withControlStream(
        entry
    ) { stream ->
        val answer = stream.request(
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_ACK) {
                addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, transferId)
            },
            ACK_ANSWERS,
        )
        when (answer.type) {
            DeviceExchangeEnvelope.TYPE_FILE_OK -> ExchangeFileAckResult.Acknowledged(
                transferId = answer.string(DeviceExchangeEnvelope.KEY_TRANSFER_ID) ?: transferId,
                storedAt = ExchangeFileTransferCodec.parseFileOkStoredAt(answer),
            )
            DeviceExchangeEnvelope.TYPE_REFUSED -> ExchangeFileAckResult.Refused(reasonOf(answer))
            else -> throw DeviceExchangeWireException("file-ack was not answered with file-ok")
        }
    }

    private suspend fun receiveData(
        session: DeviceExchangeSession,
        header: ExchangeFileDataHeader,
        request: ReceiveRequest,
    ): ExchangeFileReceiveResult {
        val tag = ExchangeFileTransferCodec.shortTransferTag(header.transferId)
        val opened = ExchangeFileTransferCodec.openBox(
            box = header.box,
            wireTransferId = header.transferId,
            wireSize = header.size,
            expectedSourceDeviceId = request.expectedSourceDeviceId,
            keys = request.keys,
        )
        if (opened is ExchangeFileBoxOpen.Failed) {
            Timber.w("Exchange file inbox box failed id=%s reason=%s", tag, opened.reason)
            return ExchangeFileReceiveResult.SealedFailed(opened.reason.name.lowercase())
        }
        val box = opened as ExchangeFileBoxOpen.Opened
        val manifest = box.manifest
        Timber.i(
            "Exchange file inbox get: id=%s files=%d sealedBytes=%d",
            tag,
            manifest.files.size,
            header.size,
        )
        return decryptAndPlace(session, header, box, request, request.deviceNames[box.fromDeviceId])
    }

    private suspend fun decryptAndPlace(
        session: DeviceExchangeSession,
        header: ExchangeFileDataHeader,
        box: ExchangeFileBoxOpen.Opened,
        request: ReceiveRequest,
        sourceDeviceName: String?,
    ): ExchangeFileReceiveResult {
        val manifest = box.manifest
        val tag = ExchangeFileTransferCodec.shortTransferTag(header.transferId)
        val stagedFiles = ArrayList<Pair<File, String>>(manifest.files.size)
        var placedResult: IncomingBatchResult.Placed? = null
        return try {
            for (file in manifest.files) {
                stagedFiles += request.sink.createStagingFile(STAGING_PREFIX) to file.name
            }
            val wireDigest = MessageDigest.getInstance(SHA_256)
            val input = E2eDigestInputStream(session.connection.input, header.size, wireDigest, request.onProgress)
            val splitter = MultiFileSplitOutputStream(manifest.files, stagedFiles.map { it.first })
            val context = currentCoroutineContext()
            val clearCount = splitter.use {
                E2eSegmentStream.open(
                    input = input,
                    output = it,
                    valueKey = E2eSegmentStream.fileValueKey(box.contentKey),
                    checkActive = { context.ensureActive() },
                    allowEmpty = true,
                )
            }
            val verified = input.count == header.size && clearCount == manifest.totalClearSize && splitter.verifyAll()
            if (!verified) {
                Timber.w("Exchange file inbox verification failed id=%s", tag)
                ExchangeFileReceiveResult.SealedFailed(REASON_INTEGRITY_MISMATCH)
            } else {
                when (val batch = request.sink.placeStagedBatch(stagedFiles)) {
                    is IncomingBatchResult.Placed -> {
                        placedResult = batch
                        ExchangeFileReceiveResult.Received(
                            transferId = header.transferId,
                            sourceDeviceId = box.fromDeviceId,
                            sourceDeviceName = sourceDeviceName,
                            fileNames = manifest.files.map { it.name },
                            placedPaths = batch.paths,
                        )
                    }
                    is IncomingBatchResult.Rejected -> {
                        Timber.w("Exchange file inbox placement rejected id=%s (%s)", tag, batch.reason)
                        ExchangeFileReceiveResult.SealedFailed(REASON_PLACEMENT_FAILED)
                    }
                }
            }
        } catch (e: E2eSegmentException) {
            Timber.w("Exchange file inbox segment failed id=%s (%s)", tag, e.message)
            ExchangeFileReceiveResult.SealedFailed(REASON_SEGMENT_FAILED)
        } finally {
            if (placedResult == null) {
                stagedFiles.forEach { (file, _) -> if (file.exists()) file.delete() }
            }
        }
    }

    private suspend fun <T> withControlStream(
        entry: DeviceExchangeAccountEntry,
        block: suspend (LiveControlStream) -> T,
    ): ExchangeClipboardAnswer<ExchangeFileInboxOutcome<T>> = when (val control = liveControl.lookup(entry.identity)) {
        is LiveControlLookup.Live -> {
            val welcome = control.stream.welcome
            val outcome = gateOutcome(welcome) ?: ExchangeFileInboxOutcome.Done(block(control.stream))
            ExchangeClipboardAnswer(welcome, outcome)
        }
        LiveControlLookup.Connecting ->
            throw IOException("exchange control stream is connecting; deferring file-inbox request")
        LiveControlLookup.None ->
            withFileSession(entry) { session -> block(StandaloneControlStream(session)) }
    }

    private suspend fun <T> withFileSession(
        entry: DeviceExchangeAccountEntry,
        block: suspend (DeviceExchangeSession) -> T,
    ): ExchangeClipboardAnswer<ExchangeFileInboxOutcome<T>> {
        val session = accounts.openAuthenticated(entry)
        return session.use {
            coroutineScope {
                val closeOnCancel = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        session.close()
                    }
                }
                val welcome = session.welcome
                val outcome = gateOutcome(welcome) ?: ExchangeFileInboxOutcome.Done(block(session))
                closeOnCancel.cancel()
                ExchangeClipboardAnswer(welcome, outcome)
            }
        }
    }

    private fun gateOutcome(welcome: DeviceExchangeWelcome): ExchangeFileInboxOutcome<Nothing>? = when {
        DeviceExchangeAccountEntry.FEATURE_FILES !in welcome.features -> ExchangeFileInboxOutcome.NotOffered
        welcome.accountKind == DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST -> ExchangeFileInboxOutcome.Guest
        DeviceExchangeAccountEntry.FEATURE_SEALED !in welcome.features -> ExchangeFileInboxOutcome.NotSealed
        else -> null
    }

    private suspend fun listDirectory(stream: LiveControlStream): DeviceExchangeDirectory? =
        stream.request(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST), DIRECTORY_ANSWERS)
            .takeIf { it.type == DeviceExchangeEnvelope.TYPE_DIRECTORY }
            ?.let(DeviceExchangeDirectory::from)

    private inner class StandaloneControlStream(
        private val session: DeviceExchangeSession,
    ) : LiveControlStream {
        override val welcome: DeviceExchangeWelcome
            get() = session.welcome

        override suspend fun request(
            envelope: DeviceExchangeEnvelope,
            expectedTypes: Set<String>,
            timeoutMs: Long,
        ): DeviceExchangeEnvelope {
            session.send(envelope)
            return awaitAnswer(session, expectedTypes)
                ?: throw DeviceExchangeWireException("${envelope.type} was not answered")
        }
    }

    private fun awaitAnswer(session: DeviceExchangeSession, answers: Set<String>): DeviceExchangeEnvelope? {
        var answer = session.receive()
        var skipped = 0
        while (answer != null && answer.type !in answers && skipped < MAX_UNRELATED_ENVELOPES) {
            answer = session.receive()
            skipped++
        }
        return answer
    }

    private fun reasonOf(answer: DeviceExchangeEnvelope): String =
        answer.string(DeviceExchangeEnvelope.KEY_REASON) ?: DeviceExchangeAccountClient.REASON_UNKNOWN

    /**
     * Streams decrypted clear bytes sequentially into staged files matching [entries] sizes and computes
     * per-file SHA-256 digests without buffering file payloads in memory.
     */
    private class MultiFileSplitOutputStream(
        private val entries: List<ExchangeFileManifestEntry>,
        private val targets: List<File>,
    ) : OutputStream() {

        private val digests = List(entries.size) { MessageDigest.getInstance(SHA_256) }
        private val writtenCounts = LongArray(entries.size)
        private var currentIndex = 0
        private var currentStream: FileOutputStream? = null

        init {
            require(entries.size == targets.size) { "entries and staged target counts must match" }
        }

        override fun write(b: Int) {
            val single = byteArrayOf(b.toByte())
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var cursor = off
            var remaining = len
            while (remaining > 0) {
                advanceCompleted()
                if (currentIndex >= entries.size) {
                    throw IOException("decrypted clear bytes exceed manifest totalClearSize")
                }
                val entry = entries[currentIndex]
                val leftInFile = entry.size - writtenCounts[currentIndex]
                val chunk = minOf(remaining.toLong(), leftInFile).toInt()
                val out = ensureOpen(currentIndex)
                out.write(b, cursor, chunk)
                digests[currentIndex].update(b, cursor, chunk)
                writtenCounts[currentIndex] += chunk
                cursor += chunk
                remaining -= chunk
                if (writtenCounts[currentIndex] == entry.size) {
                    closeCurrent()
                    currentIndex++
                }
            }
        }

        override fun close() {
            closeCurrent()
        }

        fun verifyAll(): Boolean {
            closeCurrent()
            return entries.indices.all { i ->
                val expected = entries[i]
                writtenCounts[i] == expected.size &&
                    E2eBytes.hex(digests[i].digest()).equals(expected.sha256, ignoreCase = true)
            }
        }

        private fun advanceCompleted() {
            while (currentIndex < entries.size && writtenCounts[currentIndex] >= entries[currentIndex].size) {
                currentIndex++
            }
        }

        private fun ensureOpen(index: Int): FileOutputStream =
            currentStream ?: FileOutputStream(targets[index]).also { currentStream = it }

        private fun closeCurrent() {
            currentStream?.close()
            currentStream = null
        }
    }

    private class ReceiveRequest(
        val transferId: String,
        val expectedSourceDeviceId: String?,
        val keys: ExchangeClipboardKeys?,
        val deviceNames: Map<String, String>,
        val sink: IncomingTransferFileSink,
        val onProgress: (Long) -> Unit,
    )

    private companion object {
        const val MAX_UNRELATED_ENVELOPES = 8
        const val SHA_256 = "SHA-256"
        const val STAGING_PREFIX = "fx-"
        const val REASON_INTEGRITY_MISMATCH = "integrity-mismatch"
        const val REASON_PLACEMENT_FAILED = "placement-failed"
        const val REASON_SEGMENT_FAILED = "segment-failed"

        val DIRECTORY_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_DIRECTORY, DeviceExchangeEnvelope.TYPE_REFUSED)
        val QUEUE_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_FILE_QUEUE, DeviceExchangeEnvelope.TYPE_REFUSED)
        val GET_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_FILE_DATA, DeviceExchangeEnvelope.TYPE_REFUSED)
        val ACK_ANSWERS =
            setOf(DeviceExchangeEnvelope.TYPE_FILE_OK, DeviceExchangeEnvelope.TYPE_REFUSED)
    }
}
