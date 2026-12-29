package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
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
import java.io.FileInputStream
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
     * temporary files (resuming at a sealed segment border when `file-resume` is offered and a valid local
     * checkpoint exists, 1.45 items JC-JD), verifies every file's exact byte size and SHA-256 over the
     * complete assembled bytes on disk, and places all files only after every check succeeds (item HX).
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
        val checkpointFile = checkpointFileFor(sink, entry.identity, transferId)
        val initialCheckpoint = checkpointFile?.let { loadCheckpoint(it, transferId) }
        val requestContext = ReceiveRequest(
            transferId = transferId,
            expectedSourceDeviceId = expectedSourceDeviceId,
            keys = keys,
            deviceNames = deviceNames,
            sink = sink,
            onProgress = onProgress,
            checkpointFile = checkpointFile,
        )
        val first = attemptFetch(entry, requestContext, initialCheckpoint, allowRetry = true)
        val shouldRetry = (first.result as? ExchangeFileInboxOutcome.Done)?.value is AttemptOutcome.RetryFromZero
        return if (shouldRetry) {
            val retry = attemptFetch(entry, requestContext, checkpoint = null, allowRetry = false)
            unwrapAttempt(retry)
        } else {
            unwrapAttempt(first)
        }
    }

    private suspend fun attemptFetch(
        entry: DeviceExchangeAccountEntry,
        request: ReceiveRequest,
        checkpoint: ResumeCheckpoint?,
        allowRetry: Boolean,
    ): ExchangeClipboardAnswer<ExchangeFileInboxOutcome<AttemptOutcome>> = withFileSession(entry) { session ->
        val serverResume = DeviceExchangeAccountEntry.FEATURE_FILE_RESUME in session.welcome.features
        val requestedOffset = if (allowRetry && serverResume && checkpoint != null) {
            checkpoint.sealedOffset.takeIf {
                ExchangeFileTransferCodec.isValidResumeOffset(it, checkpoint.totalSealedSize)
            } ?: 0L
        } else {
            0L
        }
        session.send(
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_GET) {
                addProperty(DeviceExchangeEnvelope.KEY_TRANSFER_ID, request.transferId)
                if (requestedOffset > 0L) {
                    addProperty(DeviceExchangeEnvelope.KEY_OFFSET, requestedOffset)
                }
            }
        )
        val answer = awaitAnswer(session, GET_ANSWERS)
        when (answer?.type) {
            DeviceExchangeEnvelope.TYPE_FILE_DATA ->
                receiveDataEnvelope(session, answer, request, requestedOffset, checkpoint, allowRetry)
            DeviceExchangeEnvelope.TYPE_REFUSED -> {
                val reason = reasonOf(answer)
                if (allowRetry && requestedOffset > 0L && reason == DeviceExchangeEnvelope.REASON_INVALID_PAYLOAD) {
                    Timber.i(
                        "Exchange file inbox invalid-payload at offset=%d id=%s; retrying from 0",
                        requestedOffset,
                        ExchangeFileTransferCodec.shortTransferTag(request.transferId),
                    )
                    clearCheckpointAndStaged(request.checkpointFile, checkpoint)
                    AttemptOutcome.RetryFromZero
                } else {
                    AttemptOutcome.Finished(ExchangeFileReceiveResult.Refused(reason))
                }
            }
            else -> throw DeviceExchangeWireException("file-get was not answered with file-data")
        }
    }

    private fun unwrapAttempt(
        answer: ExchangeClipboardAnswer<ExchangeFileInboxOutcome<AttemptOutcome>>,
    ): ExchangeClipboardAnswer<ExchangeFileInboxOutcome<ExchangeFileReceiveResult>> {
        val mapped = when (val outcome = answer.result) {
            is ExchangeFileInboxOutcome.Done -> when (val value = outcome.value) {
                is AttemptOutcome.Finished -> ExchangeFileInboxOutcome.Done(value.result)
                AttemptOutcome.RetryFromZero ->
                    ExchangeFileInboxOutcome.Done(ExchangeFileReceiveResult.SealedFailed(REASON_INTEGRITY_MISMATCH))
            }
            ExchangeFileInboxOutcome.NotOffered -> ExchangeFileInboxOutcome.NotOffered
            ExchangeFileInboxOutcome.Guest -> ExchangeFileInboxOutcome.Guest
            ExchangeFileInboxOutcome.NotSealed -> ExchangeFileInboxOutcome.NotSealed
        }
        return ExchangeClipboardAnswer(answer.welcome, mapped)
    }

    private suspend fun receiveDataEnvelope(
        session: DeviceExchangeSession,
        answer: DeviceExchangeEnvelope,
        request: ReceiveRequest,
        requestedOffset: Long,
        checkpoint: ResumeCheckpoint?,
        allowRetry: Boolean,
    ): AttemptOutcome {
        val header = ExchangeFileTransferCodec.parseFileData(answer)
            ?: throw DeviceExchangeWireException("malformed file-data envelope")
        if (header.transferId != request.transferId) {
            throw DeviceExchangeWireException("file-data transferId mismatch")
        }
        return receiveData(session, header, request, requestedOffset, checkpoint, allowRetry)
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
        requestedOffset: Long,
        checkpoint: ResumeCheckpoint?,
        allowRetry: Boolean,
    ): AttemptOutcome {
        val tag = ExchangeFileTransferCodec.shortTransferTag(header.transferId)
        val servedOffset = header.offset ?: 0L
        val mismatch = requestedOffset > 0L && servedOffset > 0L && (
            servedOffset != requestedOffset ||
                !ExchangeFileTransferCodec.isValidResumeOffset(servedOffset, header.size)
            )
        return if (mismatch) {
            Timber.w(
                "Exchange file inbox offset mismatch id=%s requested=%d served=%d size=%d",
                tag,
                requestedOffset,
                servedOffset,
                header.size,
            )
            AttemptOutcome.Finished(ExchangeFileReceiveResult.SealedFailed(REASON_OFFSET_MISMATCH))
        } else {
            openAndReceive(session, header, servedOffset, request, checkpoint, allowRetry, tag)
        }
    }

    private suspend fun openAndReceive(
        session: DeviceExchangeSession,
        header: ExchangeFileDataHeader,
        servedOffset: Long,
        request: ReceiveRequest,
        checkpoint: ResumeCheckpoint?,
        allowRetry: Boolean,
        tag: String,
    ): AttemptOutcome {
        val opened = ExchangeFileTransferCodec.openBox(
            box = header.box,
            wireTransferId = header.transferId,
            wireSize = header.size,
            expectedSourceDeviceId = request.expectedSourceDeviceId,
            keys = request.keys,
        )
        return when (opened) {
            is ExchangeFileBoxOpen.Failed -> {
                Timber.w("Exchange file inbox box failed id=%s reason=%s", tag, opened.reason)
                AttemptOutcome.Finished(ExchangeFileReceiveResult.SealedFailed(opened.reason.name.lowercase()))
            }
            is ExchangeFileBoxOpen.Opened ->
                receiveOpenedBox(
                    session = session,
                    header = header,
                    servedOffset = servedOffset,
                    box = opened,
                    context = ReceiveContext(request, checkpoint, allowRetry, tag),
                )
        }
    }

    private suspend fun receiveOpenedBox(
        session: DeviceExchangeSession,
        header: ExchangeFileDataHeader,
        servedOffset: Long,
        box: ExchangeFileBoxOpen.Opened,
        context: ReceiveContext,
    ): AttemptOutcome {
        val checkpoint = context.checkpoint
        val request = context.request
        if (servedOffset > 0L && (checkpoint == null || !checkpointMatches(checkpoint, box, header.size))) {
            Timber.i("Exchange file inbox checkpoint mismatch id=%s; restarting from 0", context.tag)
            clearCheckpointAndStaged(request.checkpointFile, checkpoint)
            return if (context.allowRetry) {
                AttemptOutcome.RetryFromZero
            } else {
                AttemptOutcome.Finished(ExchangeFileReceiveResult.SealedFailed(REASON_INTEGRITY_MISMATCH))
            }
        }
        val resumeCheckpoint = if (servedOffset > 0L) {
            checkpoint
        } else {
            if (checkpoint != null) {
                // Old server ignored offset or server omitted file-resume; start fresh from byte 0.
                clearCheckpointAndStaged(request.checkpointFile, checkpoint)
            }
            null
        }
        Timber.i(
            "Exchange file inbox get: id=%s files=%d sealedBytes=%d offset=%d",
            context.tag,
            box.manifest.files.size,
            header.size,
            servedOffset,
        )
        return AttemptOutcome.Finished(
            decryptAndPlace(
                session = session,
                header = header,
                servedOffset = servedOffset,
                box = box,
                request = request,
                sourceDeviceName = request.deviceNames[box.fromDeviceId],
                resumeCheckpoint = resumeCheckpoint,
            )
        )
    }

    private suspend fun decryptAndPlace(
        session: DeviceExchangeSession,
        header: ExchangeFileDataHeader,
        servedOffset: Long,
        box: ExchangeFileBoxOpen.Opened,
        request: ReceiveRequest,
        sourceDeviceName: String?,
        resumeCheckpoint: ResumeCheckpoint?,
    ): ExchangeFileReceiveResult {
        val manifest = box.manifest
        val tag = ExchangeFileTransferCodec.shortTransferTag(header.transferId)
        val startSegmentIndex = servedOffset / E2eSegmentStream.SEALED_SEGMENT_SIZE
        val startClearOffset = startSegmentIndex * E2eSegmentStream.SEGMENT_SIZE
        val stagedFiles = prepareStagedFiles(manifest, request.sink, resumeCheckpoint)
        val checkpointMeta = CheckpointMeta(
            contentKeySha256 = E2eBytes.hex(E2eBytes.sha256(box.contentKey)),
            manifestJson = canonicalManifestJson(manifest),
            stagedPaths = stagedFiles.map { it.first.absolutePath },
        )
        val expectedRawBytes = header.size - servedOffset
        val input = E2eDigestInputStream(
            session.connection.input,
            expectedRawBytes,
            MessageDigest.getInstance(SHA_256),
        ) { raw -> request.onProgress(servedOffset + raw) }
        var placed = false
        var keepForResume = resumeCheckpoint != null
        var failedPermanently = false
        return try {
            val splitter = MultiFileSplitOutputStream(manifest.files, stagedFiles.map { it.first }, startClearOffset)
            val context = currentCoroutineContext()
            val clearCount = splitter.use { out ->
                E2eSegmentStream.openFromSegment(
                    input = input,
                    output = out,
                    valueKey = E2eSegmentStream.fileValueKey(box.contentKey),
                    allowEmpty = true,
                    startSegmentIndex = startSegmentIndex,
                    onSegmentWritten = { nextIndex, _ ->
                        if (persistCheckpointIfNeeded(request, header, box, checkpointMeta, nextIndex, out)) {
                            keepForResume = true
                        }
                    },
                    checkActive = { context.ensureActive() },
                )
            }
            val verified = servedOffset + input.count == header.size &&
                startClearOffset + clearCount == manifest.totalClearSize &&
                splitter.verifyAll()
            val result = finalizeDecryptedBatch(verified, header, box, request, sourceDeviceName, stagedFiles, tag)
            placed = result is ExchangeFileReceiveResult.Received
            failedPermanently = !placed
            result
        } catch (e: E2eSegmentException) {
            if (input.count < expectedRawBytes && keepForResume) {
                Timber.i(
                    "Exchange file inbox stream ended short at received=%d/%d id=%s; keeping checkpoint",
                    input.count,
                    expectedRawBytes,
                    tag,
                )
                throw IOException("exchange file-data stream ended before declared size", e)
            }
            failedPermanently = true
            Timber.w("Exchange file inbox segment failed id=%s (%s)", tag, e.message)
            ExchangeFileReceiveResult.SealedFailed(REASON_SEGMENT_FAILED)
        } finally {
            if (!placed && (failedPermanently || !keepForResume)) {
                deleteFileQuietly(request.checkpointFile)
                stagedFiles.forEach { (file, _) -> deleteFileQuietly(file) }
            }
        }
    }

    private fun persistCheckpointIfNeeded(
        request: ReceiveRequest,
        header: ExchangeFileDataHeader,
        box: ExchangeFileBoxOpen.Opened,
        meta: CheckpointMeta,
        nextSegmentIndex: Long,
        out: MultiFileSplitOutputStream,
    ): Boolean {
        val file = request.checkpointFile
        val nextSealedOffset = nextSegmentIndex * E2eSegmentStream.SEALED_SEGMENT_SIZE
        val shouldPersist = file != null && nextSealedOffset < header.size
        if (shouldPersist) {
            out.flushDurable()
            saveCheckpoint(
                requireNotNull(file),
                ResumeCheckpoint(
                    transferId = header.transferId,
                    fromDeviceId = box.fromDeviceId,
                    contentKeySha256 = meta.contentKeySha256,
                    manifestJson = meta.manifestJson,
                    manifestSizes = box.manifest.files.map { it.size },
                    totalClearSize = box.manifest.totalClearSize,
                    totalSealedSize = header.size,
                    completedSegments = nextSegmentIndex,
                    stagedPaths = meta.stagedPaths,
                ),
            )
        }
        return shouldPersist
    }

    private suspend fun finalizeDecryptedBatch(
        verified: Boolean,
        header: ExchangeFileDataHeader,
        box: ExchangeFileBoxOpen.Opened,
        request: ReceiveRequest,
        sourceDeviceName: String?,
        stagedFiles: List<Pair<File, String>>,
        tag: String,
    ): ExchangeFileReceiveResult = if (!verified) {
        Timber.w("Exchange file inbox verification failed id=%s", tag)
        ExchangeFileReceiveResult.SealedFailed(REASON_INTEGRITY_MISMATCH)
    } else {
        when (val batch = request.sink.placeStagedBatch(stagedFiles)) {
            is IncomingBatchResult.Placed -> {
                deleteFileQuietly(request.checkpointFile)
                ExchangeFileReceiveResult.Received(
                    transferId = header.transferId,
                    sourceDeviceId = box.fromDeviceId,
                    sourceDeviceName = sourceDeviceName,
                    fileNames = box.manifest.files.map { it.name },
                    placedPaths = batch.paths,
                )
            }
            is IncomingBatchResult.Rejected -> {
                Timber.w("Exchange file inbox placement rejected id=%s (%s)", tag, batch.reason)
                ExchangeFileReceiveResult.SealedFailed(REASON_PLACEMENT_FAILED)
            }
        }
    }

    private class CheckpointMeta(
        val contentKeySha256: String,
        val manifestJson: String,
        val stagedPaths: List<String>,
    )

    private suspend fun prepareStagedFiles(
        manifest: ExchangeFileManifest,
        sink: IncomingTransferFileSink,
        resumeCheckpoint: ResumeCheckpoint?,
    ): List<Pair<File, String>> = if (resumeCheckpoint != null) {
        manifest.files.mapIndexed { index, file -> File(resumeCheckpoint.stagedPaths[index]) to file.name }
    } else {
        manifest.files.map { file -> sink.createStagingFile(STAGING_PREFIX) to file.name }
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
            withFileSession(entry) { session -> block(StandaloneLiveControlStream(session)) }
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

    private class ReceiveContext(
        val request: ReceiveRequest,
        val checkpoint: ResumeCheckpoint?,
        val allowRetry: Boolean,
        val tag: String,
    )

    private sealed interface AttemptOutcome {
        data class Finished(val result: ExchangeFileReceiveResult) : AttemptOutcome
        data object RetryFromZero : AttemptOutcome
    }

    private class ReceiveRequest(
        val transferId: String,
        val expectedSourceDeviceId: String?,
        val keys: ExchangeClipboardKeys?,
        val deviceNames: Map<String, String>,
        val sink: IncomingTransferFileSink,
        val onProgress: (Long) -> Unit,
        val checkpointFile: File?,
    )

    private companion object {
        const val MAX_UNRELATED_ENVELOPES = 8
        const val SHA_256 = "SHA-256"
        const val STAGING_PREFIX = "fx-"
        const val REASON_INTEGRITY_MISMATCH = "integrity-mismatch"
        const val REASON_OFFSET_MISMATCH = "offset-mismatch"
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

private const val CHECKPOINT_PREFIX = "fx-resume-"
private const val CHECKPOINT_SUFFIX = ".json"
private const val CHECKPOINT_KEY_LEN = 32
private const val VERIFY_BUFFER_BYTES = 64 * 1024
private const val FILE_SHA_256 = "SHA-256"

private const val CK_TRANSFER_ID = "transferId"
private const val CK_FROM_DEVICE_ID = "fromDeviceId"
private const val CK_KEY_SHA256 = "contentKeySha256"
private const val CK_MANIFEST = "manifest"
private const val CK_SIZES = "sizes"
private const val CK_PATHS = "stagedPaths"
private const val CK_TOTAL_CLEAR = "totalClearSize"
private const val CK_TOTAL_SEALED = "totalSealedSize"
private const val CK_SEGMENTS = "completedSegments"
private const val CK_CREATED_AT = "createdAtEpochMs"
private const val CK_FILES = "files"
private const val CK_NAME = "name"
private const val CK_SIZE = "size"
private const val CK_SHA256 = "sha256"
private const val CK_MIME = "mimeType"

private data class ResumeCheckpoint(
    val transferId: String,
    val fromDeviceId: String,
    val contentKeySha256: String,
    val manifestJson: String,
    val manifestSizes: List<Long>,
    val totalClearSize: Long,
    val totalSealedSize: Long,
    val completedSegments: Long,
    val stagedPaths: List<String>,
) {
    val sealedOffset: Long get() = completedSegments * E2eSegmentStream.SEALED_SEGMENT_SIZE
    val clearOffset: Long get() = completedSegments * E2eSegmentStream.SEGMENT_SIZE
}

/**
 * Streams decrypted clear bytes sequentially into staged files matching [entries] sizes (starting at
 * [startClearOffset] when resuming) and verifies every file's complete length and SHA-256 on disk
 * from byte 0 (item JD) so prior staged bytes and newly decrypted bytes are verified together.
 */
private class MultiFileSplitOutputStream(
    private val entries: List<ExchangeFileManifestEntry>,
    private val targets: List<File>,
    startClearOffset: Long = 0L,
) : OutputStream() {

    private val writtenCounts = LongArray(entries.size) { index ->
        expectedStagedPrefix(entries.map { it.size }, startClearOffset, index)
    }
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
            writtenCounts[currentIndex] += chunk
            cursor += chunk
            remaining -= chunk
            if (writtenCounts[currentIndex] == entry.size) {
                closeCurrent()
                currentIndex++
            }
        }
    }

    fun flushDurable() {
        currentStream?.let { stream ->
            stream.flush()
            stream.fd.sync()
        }
    }

    override fun close() {
        closeCurrent()
    }

    fun verifyAll(): Boolean {
        closeCurrent()
        val buffer = ByteArray(VERIFY_BUFFER_BYTES)
        return entries.indices.all { i ->
            val expected = entries[i]
            val file = targets[i]
            writtenCounts[i] == expected.size &&
                file.length() == expected.size &&
                sha256File(file, buffer).equals(expected.sha256, ignoreCase = true)
        }
    }

    private fun sha256File(file: File, buffer: ByteArray): String {
        val digest = MessageDigest.getInstance(FILE_SHA_256)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return E2eBytes.hex(digest.digest())
    }

    private fun advanceCompleted() {
        while (currentIndex < entries.size && writtenCounts[currentIndex] >= entries[currentIndex].size) {
            currentIndex++
        }
    }

    private fun ensureOpen(index: Int): FileOutputStream =
        currentStream ?: FileOutputStream(targets[index], writtenCounts[index] > 0L).also { currentStream = it }

    private fun closeCurrent() {
        currentStream?.close()
        currentStream = null
    }
}

private fun expectedStagedPrefix(sizes: List<Long>, clearOffset: Long, index: Int): Long {
    var fileStart = 0L
    for (i in 0 until index) {
        fileStart += sizes[i]
    }
    return (clearOffset - fileStart).coerceIn(0L, sizes[index])
}

private fun checkpointFileFor(sink: IncomingTransferFileSink, entryIdentity: String, transferId: String): File? {
    val dir = sink.checkpointDirectory() ?: return null
    val key = E2eBytes.hex(E2eBytes.sha256(E2eBytes.utf8("$entryIdentity\n$transferId"))).take(CHECKPOINT_KEY_LEN)
    return File(dir, "$CHECKPOINT_PREFIX$key$CHECKPOINT_SUFFIX")
}

private fun loadCheckpoint(file: File, expectedTransferId: String): ResumeCheckpoint? {
    if (!file.isFile) return null
    val parsed = try {
        parseCheckpointJson(JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject)
    } catch (_: IOException) {
        null
    } catch (_: JsonParseException) {
        null
    } catch (_: IllegalStateException) {
        null
    } catch (_: NumberFormatException) {
        null
    }
    val valid = parsed != null && isCheckpointUsable(parsed, expectedTransferId)
    return if (valid) {
        parsed
    } else {
        clearCheckpointAndStaged(file, parsed)
        null
    }
}

private fun parseCheckpointJson(obj: JsonObject): ResumeCheckpoint? {
    val transferId = obj.get(CK_TRANSFER_ID)?.asString
    val fromDeviceId = obj.get(CK_FROM_DEVICE_ID)?.asString
    val contentKeySha256 = obj.get(CK_KEY_SHA256)?.asString
    val manifestJson = obj.get(CK_MANIFEST)?.asString
    val sizesArray = obj.get(CK_SIZES)?.takeIf(JsonElement::isJsonArray)?.asJsonArray
    val pathsArray = obj.get(CK_PATHS)?.takeIf(JsonElement::isJsonArray)?.asJsonArray
    val totalClear = obj.get(CK_TOTAL_CLEAR)?.asLong
    val totalSealed = obj.get(CK_TOTAL_SEALED)?.asLong
    val completed = obj.get(CK_SEGMENTS)?.asLong
    val allPresent = transferId != null && fromDeviceId != null && contentKeySha256 != null &&
        manifestJson != null && sizesArray != null && pathsArray != null &&
        totalClear != null && totalSealed != null && completed != null
    return if (allPresent) {
        ResumeCheckpoint(
            transferId = requireNotNull(transferId),
            fromDeviceId = requireNotNull(fromDeviceId),
            contentKeySha256 = requireNotNull(contentKeySha256),
            manifestJson = requireNotNull(manifestJson),
            manifestSizes = requireNotNull(sizesArray).map { it.asLong },
            totalClearSize = requireNotNull(totalClear),
            totalSealedSize = requireNotNull(totalSealed),
            completedSegments = requireNotNull(completed),
            stagedPaths = requireNotNull(pathsArray).map { it.asString },
        )
    } else {
        null
    }
}

private fun isCheckpointUsable(cp: ResumeCheckpoint, expectedTransferId: String): Boolean {
    val sizesMatch = cp.manifestSizes.isNotEmpty() &&
        cp.manifestSizes.size == cp.stagedPaths.size &&
        cp.manifestSizes.all { it >= 0L } &&
        cp.manifestSizes.sum() == cp.totalClearSize
    val borderValid = cp.transferId == expectedTransferId &&
        cp.completedSegments > 0L &&
        ExchangeFileTransferCodec.isValidResumeOffset(cp.sealedOffset, cp.totalSealedSize) &&
        cp.clearOffset < cp.totalClearSize
    return sizesMatch && borderValid && cp.stagedPaths.indices.all { i ->
        val file = File(cp.stagedPaths[i])
        file.isFile && file.length() == expectedStagedPrefix(cp.manifestSizes, cp.clearOffset, i)
    }
}

private fun checkpointMatches(
    cp: ResumeCheckpoint,
    box: ExchangeFileBoxOpen.Opened,
    wireSize: Long,
): Boolean =
    cp.fromDeviceId == box.fromDeviceId &&
        cp.contentKeySha256 == E2eBytes.hex(E2eBytes.sha256(box.contentKey)) &&
        cp.manifestJson == canonicalManifestJson(box.manifest) &&
        cp.totalClearSize == box.manifest.totalClearSize &&
        cp.totalSealedSize == wireSize

private fun saveCheckpoint(file: File, cp: ResumeCheckpoint) {
    val json = JsonObject().apply {
        addProperty(CK_TRANSFER_ID, cp.transferId)
        addProperty(CK_FROM_DEVICE_ID, cp.fromDeviceId)
        addProperty(CK_KEY_SHA256, cp.contentKeySha256)
        addProperty(CK_MANIFEST, cp.manifestJson)
        add(CK_SIZES, JsonArray().apply { cp.manifestSizes.forEach(::add) })
        addProperty(CK_TOTAL_CLEAR, cp.totalClearSize)
        addProperty(CK_TOTAL_SEALED, cp.totalSealedSize)
        addProperty(CK_SEGMENTS, cp.completedSegments)
        add(CK_PATHS, JsonArray().apply { cp.stagedPaths.forEach(::add) })
    }
    val tmp = File(file.parentFile, "${file.name}.tmp")
    tmp.writeText(json.toString(), Charsets.UTF_8)
    if (!tmp.renameTo(file)) {
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            deleteFileQuietly(tmp)
            throw IOException("could not persist file-resume checkpoint")
        }
    }
}

private fun clearCheckpointAndStaged(checkpointFile: File?, checkpoint: ResumeCheckpoint?) {
    deleteFileQuietly(checkpointFile)
    checkpoint?.stagedPaths?.forEach { path -> deleteFileQuietly(File(path)) }
}

private fun deleteFileQuietly(file: File?) {
    if (file != null && file.exists()) {
        file.delete()
    }
}

private fun canonicalManifestJson(manifest: ExchangeFileManifest): String = JsonObject().apply {
    addProperty(CK_TRANSFER_ID, manifest.transferId)
    addProperty(CK_CREATED_AT, manifest.createdAtEpochMs)
    add(
        CK_FILES,
        JsonArray().apply {
            manifest.files.forEach { entry ->
                add(
                    JsonObject().apply {
                        addProperty(CK_NAME, entry.name)
                        addProperty(CK_SIZE, entry.size)
                        addProperty(CK_SHA256, entry.sha256.lowercase())
                        addProperty(CK_MIME, entry.mimeType)
                    }
                )
            }
        },
    )
}.toString()
