package com.sza.fastmediasorter.ui.browse.transfer

import android.app.PendingIntent
import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.UndoOperation

// S0957: BrowseFileTransferRequest, its nested BrowseFileTransferSource and BrowseFileTransferTerminalPayload
// are Gson field-reflection persisted to disk (active_request.json / terminal_event.json) and read back by a
// @HiltWorker that outlives the process. Without @SerializedName R8 renames the fields, so a Play auto-update
// mid-transfer (new R8 mapping between write and read) desyncs the JSON keys. Pinning every persisted field to
// an explicit wire name makes the format R8-independent and stable across app updates while keeping obfuscation.
data class BrowseFileTransferRequest(
    @SerializedName("operationType") val operationType: FileOperationType,
    @SerializedName("sourceResourceId") val sourceResourceId: Long,
    @SerializedName("sourceResourceName") val sourceResourceName: String,
    @SerializedName("sourceCredentialsId") val sourceCredentialsId: String?,
    @SerializedName("currentBrowsePath") val currentBrowsePath: String?,
    @SerializedName("destinationPath") val destinationPath: String,
    @SerializedName("destinationName") val destinationName: String,
    @SerializedName("destinationResourceId") val destinationResourceId: Long? = null,
    @SerializedName("overwriteFiles") val overwriteFiles: Boolean,
    @SerializedName("sources") val sources: List<BrowseFileTransferSource>,
    @SerializedName("softDelete") val softDelete: Boolean = false,
    // S1370: true when the sources are staging storage created for this operation (share-receive caches
    // the incoming stream before the destination is picked). The requester finishes before the transfer
    // does, so it cannot delete them itself without pulling the files out from under the running worker -
    // the worker owns the purge instead, on every terminal outcome.
    @SerializedName("sourcesOwnedByOperation") val sourcesOwnedByOperation: Boolean = false,
    @SerializedName("stagingDirectoryPath") val stagingDirectoryPath: String? = null,
    // S1326: true when this transfer is itself the reversal of an earlier one. The worker suppresses the
    // undo record for such a run, otherwise the reversal registers its own record and the tree ping-pongs.
    @SerializedName("isUndo") val isUndo: Boolean = false,
)

data class BrowseFileTransferSource(
    @SerializedName("path") val path: String,
    @SerializedName("displayName") val displayName: String,
    @SerializedName("size") val size: Long,
    @SerializedName("isDirectory") val isDirectory: Boolean,
)

data class BrowseFileTransferProgressSnapshot(
    val operationType: FileOperationType,
    val totalFiles: Int,
    val currentIndex: Int,
    val currentFile: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val speedBytesPerSecond: Long,
    val completedOperationBytes: Long,
    val totalOperationBytes: Long,
)

sealed interface BrowseFileTransferTerminalEvent {
    val workId: String
    val operationType: FileOperationType

    data class Success(
        override val workId: String,
        override val operationType: FileOperationType,
        val processedCount: Int,
        val undoOperation: UndoOperation?,
        val skippedCount: Int = 0,
        val skippedNames: List<String> = emptyList(),
        val destinationName: String? = null,
        val destinationResourceId: Long? = null,
        // Files the provider could not move into the trash and were deleted permanently instead.
        val softDeleteFallbackCount: Int = 0,
        // Files that went into Android's own trash, which this app cannot undo.
        val systemTrashCount: Int = 0,
        val dateNotPreservedRemote: Boolean = false,
        val dateNotPreservedLocal: Boolean = false,
    ) : BrowseFileTransferTerminalEvent

    data class PartialSuccess(
        override val workId: String,
        override val operationType: FileOperationType,
        val processedCount: Int,
        val failedCount: Int,
        val details: String?,
        val undoOperation: UndoOperation?,
        val skippedCount: Int = 0,
        val skippedNames: List<String> = emptyList(),
        // S4037: the typed host-key mismatch pair behind the failed files, carried as data because the
        // worker's exception does not survive the persisted payload; both null or both set.
        val hostKeyExpected: String? = null,
        val hostKeyActual: String? = null,
        val destinationName: String? = null,
        val destinationResourceId: Long? = null,
        val softDeleteFallbackCount: Int = 0,
        val systemTrashCount: Int = 0,
        val pinRefused: Boolean = false,
        val pinRefusedResourceId: Long? = null,
        val dateNotPreservedRemote: Boolean = false,
        val dateNotPreservedLocal: Boolean = false,
    ) : BrowseFileTransferTerminalEvent

    data class Failure(
        override val workId: String,
        override val operationType: FileOperationType,
        val message: String,
        val details: String? = null,
        // S4037: see PartialSuccess.hostKeyExpected.
        val hostKeyExpected: String? = null,
        val hostKeyActual: String? = null,
        val destinationName: String? = null,
        val pinRefused: Boolean = false,
        val pinRefusedResourceId: Long? = null,
    ) : BrowseFileTransferTerminalEvent

    data class AuthenticationRequired(
        override val workId: String,
        override val operationType: FileOperationType,
        val provider: String,
        val message: String? = null,
    ) : BrowseFileTransferTerminalEvent

    data class PermissionRequired(
        override val workId: String,
        override val operationType: FileOperationType,
        val pendingIntent: PendingIntent? = null,
        // Not stored: a replayed payload has no PendingIntent either, so it never launches a prompt.
        val grantOnly: Boolean = false,
        // Not stored for the same reason; a "no" to the prompt removes them.
        val pendingCopies: List<String> = emptyList(),
    ) : BrowseFileTransferTerminalEvent

    data class Cancelled(
        override val workId: String,
        override val operationType: FileOperationType,
    ) : BrowseFileTransferTerminalEvent
}

data class BrowseFileTransferTerminalPayload(
    @SerializedName("kind") val kind: String,
    @SerializedName("workId") val workId: String,
    // S1671: declared as the enum, not a String holding its name. Enum.name and Enum.valueOf read and write
    // the constant name and never consult @SerializedName, so carrying the value as a String routed it past
    // the pin S1661 put on FileOperationType and valueOf threw on a blob written under a different R8 mapping.
    // Gson's enum adapter writes the pinned wire name, which repeats the constant name, so the bytes on disk
    // are unchanged and a payload parked by an earlier release keeps parsing. An unknown name now decodes to
    // null and is caught by isStructurallyIntact at the read boundary instead of throwing at the consumer.
    @SerializedName("operationType") val operationType: FileOperationType,
    @SerializedName("processedCount") val processedCount: Int = 0,
    @SerializedName("failedCount") val failedCount: Int = 0,
    @SerializedName("message") val message: String? = null,
    @SerializedName("details") val details: String? = null,
    @SerializedName("provider") val provider: String? = null,
    @SerializedName("undoSourceFiles") val undoSourceFiles: List<String> = emptyList(),
    @SerializedName("undoDestinationFolder") val undoDestinationFolder: String? = null,
    @SerializedName("undoCopiedFiles") val undoCopiedFiles: List<String> = emptyList(),
    // S1326: nullable rather than defaulted, unlike the file lists above. The injected Gson is plain
    // reflection Gson, which allocates through Unsafe and never runs the Kotlin constructor, so a key
    // absent from a terminal_event.json written by an earlier build arrives as null whatever the default
    // says. That replay across an app update is the case this file's S0957 comment exists for.
    @SerializedName("undoSourceDirectories") val undoSourceDirectories: List<String>? = null,
    @SerializedName("undoCopiedDirectories") val undoCopiedDirectories: List<String>? = null,
    // 0 marks "written before this field existed"; the reader then falls back to read time.
    @SerializedName("undoTimestamp") val undoTimestamp: Long = 0L,
    // Nullable for the S1326 reason above: a blob written by an earlier build lacks the key.
    @SerializedName("skippedCount") val skippedCount: Int = 0,
    @SerializedName("skippedNames") val skippedNames: List<String>? = null,
    // S4037: nullable for the S1326 reason above - an earlier build's blob lacks both keys, which reads as
    // "no typed mismatch" and keeps the static failure message.
    @SerializedName("hostKeyExpected") val hostKeyExpected: String? = null,
    @SerializedName("hostKeyActual") val hostKeyActual: String? = null,
    @SerializedName("destinationName") val destinationName: String? = null,
    // Nullable for the S1326 reason above: an earlier build's blob lacks this key.
    @SerializedName("destinationResourceId") val destinationResourceId: Long? = null,
    // A blob written before this key existed reads as 0 (JVM default under Unsafe allocation): no fallback.
    @SerializedName("softDeleteFallbackCount") val softDeleteFallbackCount: Int = 0,
    @SerializedName("systemTrashCount") val systemTrashCount: Int = 0,
    @SerializedName("pinRefused") val pinRefused: Boolean = false,
    @SerializedName("pinRefusedResourceId") val pinRefusedResourceId: Long? = null,
    @SerializedName("dateNotPreservedRemote") val dateNotPreservedRemote: Boolean = false,
    @SerializedName("dateNotPreservedLocal") val dateNotPreservedLocal: Boolean = false,
)

// S1638: none of these types has a no-arg constructor, so Gson allocates the instance directly and leaves
// every key it did not find in the JSON at the JVM default - a property Kotlin declares non-null can hold
// null. Such an object throws far away from the read that produced it: the transfer worker walks
// `request.sources` inside its own `finally` while purging staged sources, so the NPE would replace the
// transfer's real outcome instead of surfacing as a bad read. The store checks intactness at the read
// boundary and drops a failing blob, which is the degradation callers already handle. Each comparison below
// is "always false" to the compiler and true at runtime - that is the point, and why the suppression is
// deliberate rather than incidental.
@Suppress("SENSELESS_COMPARISON")
internal fun BrowseFileTransferSource.isStructurallyIntact(): Boolean =
    path != null && displayName != null

@Suppress("SENSELESS_COMPARISON")
internal fun BrowseFileTransferRequest.isStructurallyIntact(): Boolean =
    operationType != null &&
        sourceResourceName != null &&
        destinationPath != null &&
        destinationName != null &&
        sources != null &&
        sources.all { it != null && it.isStructurallyIntact() }

@Suppress("SENSELESS_COMPARISON")
internal fun BrowseFileTransferTerminalPayload.isStructurallyIntact(): Boolean =
    kind != null &&
        workId != null &&
        operationType != null &&
        undoSourceFiles != null &&
        undoCopiedFiles != null

private const val KIND_SUCCESS = "success"
private const val KIND_PARTIAL = "partial"
private const val KIND_FAILURE = "failure"
private const val KIND_AUTH = "auth"
private const val KIND_PERMISSION = "permission"
private const val KIND_CANCELLED = "cancelled"

fun BrowseFileTransferTerminalEvent.toPayload(): BrowseFileTransferTerminalPayload = when (this) {
    is BrowseFileTransferTerminalEvent.Success -> BrowseFileTransferTerminalPayload(
        kind = KIND_SUCCESS,
        workId = workId,
        operationType = operationType,
        processedCount = processedCount,
        skippedCount = skippedCount,
        skippedNames = skippedNames,
        destinationName = destinationName,
        destinationResourceId = destinationResourceId,
        undoSourceFiles = undoOperation?.sourceFiles.orEmpty(),
        undoDestinationFolder = undoOperation?.destinationFolder,
        undoCopiedFiles = undoOperation?.copiedFiles.orEmpty(),
        undoSourceDirectories = undoOperation?.sourceDirectories,
        undoCopiedDirectories = undoOperation?.copiedDirectories,
        undoTimestamp = undoOperation?.timestamp ?: 0L,
        softDeleteFallbackCount = softDeleteFallbackCount,
        systemTrashCount = systemTrashCount,
        dateNotPreservedRemote = dateNotPreservedRemote,
        dateNotPreservedLocal = dateNotPreservedLocal,
    )
    is BrowseFileTransferTerminalEvent.PartialSuccess -> BrowseFileTransferTerminalPayload(
        kind = KIND_PARTIAL,
        workId = workId,
        operationType = operationType,
        processedCount = processedCount,
        failedCount = failedCount,
        details = details,
        skippedCount = skippedCount,
        skippedNames = skippedNames,
        destinationName = destinationName,
        destinationResourceId = destinationResourceId,
        undoSourceFiles = undoOperation?.sourceFiles.orEmpty(),
        undoDestinationFolder = undoOperation?.destinationFolder,
        undoCopiedFiles = undoOperation?.copiedFiles.orEmpty(),
        undoSourceDirectories = undoOperation?.sourceDirectories,
        undoCopiedDirectories = undoOperation?.copiedDirectories,
        undoTimestamp = undoOperation?.timestamp ?: 0L,
        hostKeyExpected = hostKeyExpected,
        hostKeyActual = hostKeyActual,
        softDeleteFallbackCount = softDeleteFallbackCount,
        systemTrashCount = systemTrashCount,
        pinRefused = pinRefused,
        pinRefusedResourceId = pinRefusedResourceId,
        dateNotPreservedRemote = dateNotPreservedRemote,
        dateNotPreservedLocal = dateNotPreservedLocal,
    )
    is BrowseFileTransferTerminalEvent.Failure -> BrowseFileTransferTerminalPayload(
        kind = KIND_FAILURE,
        workId = workId,
        operationType = operationType,
        message = message,
        details = details,
        hostKeyExpected = hostKeyExpected,
        hostKeyActual = hostKeyActual,
        destinationName = destinationName,
        pinRefused = pinRefused,
        pinRefusedResourceId = pinRefusedResourceId,
    )
    is BrowseFileTransferTerminalEvent.AuthenticationRequired -> BrowseFileTransferTerminalPayload(
        kind = KIND_AUTH,
        workId = workId,
        operationType = operationType,
        provider = provider,
        message = message,
    )
    is BrowseFileTransferTerminalEvent.PermissionRequired -> BrowseFileTransferTerminalPayload(
        kind = KIND_PERMISSION,
        workId = workId,
        operationType = operationType,
    )
    is BrowseFileTransferTerminalEvent.Cancelled -> BrowseFileTransferTerminalPayload(
        kind = KIND_CANCELLED,
        workId = workId,
        operationType = operationType,
    )
}

fun BrowseFileTransferTerminalPayload.toEvent(
    pendingIntent: PendingIntent? = null,
): BrowseFileTransferTerminalEvent {
    val undoOperation = buildUndoOperation()
    return when (kind) {
        KIND_SUCCESS -> BrowseFileTransferTerminalEvent.Success(
            workId = workId,
            operationType = operationType,
            processedCount = processedCount,
            undoOperation = undoOperation,
            skippedCount = skippedCount,
            skippedNames = skippedNames.orEmpty(),
            destinationName = destinationName,
            destinationResourceId = destinationResourceId,
            softDeleteFallbackCount = softDeleteFallbackCount,
            systemTrashCount = systemTrashCount,
            dateNotPreservedRemote = dateNotPreservedRemote,
            dateNotPreservedLocal = dateNotPreservedLocal,
        )
        KIND_PARTIAL -> BrowseFileTransferTerminalEvent.PartialSuccess(
            workId = workId,
            operationType = operationType,
            processedCount = processedCount,
            failedCount = failedCount,
            details = details,
            undoOperation = undoOperation,
            skippedCount = skippedCount,
            skippedNames = skippedNames.orEmpty(),
            hostKeyExpected = hostKeyExpected,
            hostKeyActual = hostKeyActual,
            destinationName = destinationName,
            destinationResourceId = destinationResourceId,
            softDeleteFallbackCount = softDeleteFallbackCount,
            systemTrashCount = systemTrashCount,
            pinRefused = pinRefused,
            pinRefusedResourceId = pinRefusedResourceId,
            dateNotPreservedRemote = dateNotPreservedRemote,
            dateNotPreservedLocal = dateNotPreservedLocal,
        )
        KIND_FAILURE -> BrowseFileTransferTerminalEvent.Failure(
            workId = workId,
            operationType = operationType,
            message = message ?: "",
            details = details,
            hostKeyExpected = hostKeyExpected,
            hostKeyActual = hostKeyActual,
            destinationName = destinationName,
            pinRefused = pinRefused,
            pinRefusedResourceId = pinRefusedResourceId,
        )
        KIND_AUTH -> BrowseFileTransferTerminalEvent.AuthenticationRequired(
            workId = workId,
            operationType = operationType,
            provider = provider.orEmpty(),
            message = message,
        )
        KIND_PERMISSION -> BrowseFileTransferTerminalEvent.PermissionRequired(
            workId = workId,
            operationType = operationType,
            pendingIntent = pendingIntent,
        )
        else -> BrowseFileTransferTerminalEvent.Cancelled(
            workId = workId,
            operationType = operationType,
        )
    }
}

private fun BrowseFileTransferTerminalPayload.buildUndoOperation(): UndoOperation? {
    val hasFiles = undoSourceFiles.isNotEmpty() &&
        !undoDestinationFolder.isNullOrBlank() &&
        undoCopiedFiles.isNotEmpty()
    // S1326: read through orEmpty - a payload written by a build without these keys arrives as null.
    val directorySources = undoSourceDirectories.orEmpty()
    val directoryCopies = undoCopiedDirectories.orEmpty()
    val hasDirectories = directorySources.isNotEmpty() && directoryCopies.isNotEmpty()
    if (!hasFiles && !hasDirectories) return null
    return UndoOperation(
        type = operationType,
        sourceFiles = if (hasFiles) undoSourceFiles else emptyList(),
        destinationFolder = undoDestinationFolder,
        copiedFiles = if (hasFiles) undoCopiedFiles else null,
        oldNames = null,
        // S1326: the recorded completion time, so a record replayed after process death reports when the
        // transfer actually finished instead of restarting the expiry window at read time.
        timestamp = undoTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis(),
        sourceDirectories = if (hasDirectories) directorySources else emptyList(),
        copiedDirectories = if (hasDirectories) directoryCopies else emptyList(),
    )
}
