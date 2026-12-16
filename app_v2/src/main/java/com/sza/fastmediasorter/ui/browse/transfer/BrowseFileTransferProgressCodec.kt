package com.sza.fastmediasorter.ui.browse.transfer

import androidx.work.Data
import androidx.work.workDataOf
import com.sza.fastmediasorter.domain.model.FileOperationType

object BrowseFileTransferProgressCodec {

    private const val KEY_KIND = "browse_transfer_kind"
    private const val KEY_WORK_ID = "browse_transfer_work_id"
    private const val KEY_OPERATION_TYPE = "browse_transfer_operation_type"
    private const val KEY_TOTAL_FILES = "browse_transfer_total_files"
    private const val KEY_CURRENT_INDEX = "browse_transfer_current_index"
    private const val KEY_CURRENT_FILE = "browse_transfer_current_file"
    private const val KEY_BYTES_TRANSFERRED = "browse_transfer_bytes_transferred"
    private const val KEY_TOTAL_BYTES = "browse_transfer_total_bytes"
    private const val KEY_SPEED = "browse_transfer_speed"
    private const val KEY_COMPLETED_BYTES = "browse_transfer_completed_bytes"
    private const val KEY_TOTAL_OPERATION_BYTES = "browse_transfer_total_operation_bytes"
    private const val KEY_PROVIDER = "browse_transfer_provider"
    private const val KEY_MESSAGE = "browse_transfer_message"
    private const val KEY_PROCESSED_COUNT = "browse_transfer_processed_count"
    private const val KEY_SKIPPED_COUNT = "browse_transfer_skipped_count"
    private const val KEY_SKIPPED_NAMES = "browse_transfer_skipped_names"
    private const val KEY_DESTINATION_NAME = "browse_transfer_destination_name"
    private const val KEY_PIN_REFUSED = "browse_transfer_pin_refused"
    private const val KEY_PIN_REFUSED_RESOURCE_ID = "browse_transfer_pin_refused_resource_id"
    private const val NO_RESOURCE_ID = -1L

    private const val KIND_PROGRESS = "progress"
    private const val KIND_SUCCESS = "success"
    private const val KIND_PARTIAL = "partial"
    private const val KIND_FAILURE = "failure"
    private const val KIND_AUTH = "auth"
    private const val KIND_PERMISSION = "permission"
    private const val KIND_CANCELLED = "cancelled"

    fun encodeProgress(workId: String, snapshot: BrowseFileTransferProgressSnapshot): Data = workDataOf(
        KEY_KIND to KIND_PROGRESS,
        KEY_WORK_ID to workId,
        KEY_OPERATION_TYPE to snapshot.operationType.name,
        KEY_TOTAL_FILES to snapshot.totalFiles,
        KEY_CURRENT_INDEX to snapshot.currentIndex,
        KEY_CURRENT_FILE to snapshot.currentFile,
        KEY_BYTES_TRANSFERRED to snapshot.bytesTransferred,
        KEY_TOTAL_BYTES to snapshot.totalBytes,
        KEY_SPEED to snapshot.speedBytesPerSecond,
        KEY_COMPLETED_BYTES to snapshot.completedOperationBytes,
        KEY_TOTAL_OPERATION_BYTES to snapshot.totalOperationBytes,
    )

    fun decodeProgress(data: Data): BrowseFileTransferProgressSnapshot? {
        if (data.getString(KEY_KIND) != KIND_PROGRESS) return null
        val operationType = data.getString(KEY_OPERATION_TYPE)?.let(FileOperationType::valueOf) ?: return null
        return BrowseFileTransferProgressSnapshot(
            operationType = operationType,
            totalFiles = data.getInt(KEY_TOTAL_FILES, 0),
            currentIndex = data.getInt(KEY_CURRENT_INDEX, 0),
            currentFile = data.getString(KEY_CURRENT_FILE).orEmpty(),
            bytesTransferred = data.getLong(KEY_BYTES_TRANSFERRED, 0L),
            totalBytes = data.getLong(KEY_TOTAL_BYTES, 0L),
            speedBytesPerSecond = data.getLong(KEY_SPEED, 0L),
            completedOperationBytes = data.getLong(KEY_COMPLETED_BYTES, 0L),
            totalOperationBytes = data.getLong(KEY_TOTAL_OPERATION_BYTES, 0L),
        )
    }

    fun encodeTerminalFallback(event: BrowseFileTransferTerminalEvent): Data = when (event) {
        is BrowseFileTransferTerminalEvent.Success -> encodeOutcomeFallback(
            kind = KIND_SUCCESS,
            event = event,
            processedCount = event.processedCount,
            skippedCount = event.skippedCount,
            skippedNames = event.skippedNames,
            destinationName = event.destinationName,
        )
        is BrowseFileTransferTerminalEvent.PartialSuccess -> encodeOutcomeFallback(
            kind = KIND_PARTIAL,
            event = event,
            processedCount = event.processedCount,
            skippedCount = event.skippedCount,
            skippedNames = event.skippedNames,
            destinationName = event.destinationName,
            pinRefused = event.pinRefused,
            pinRefusedResourceId = event.pinRefusedResourceId,
        )
        is BrowseFileTransferTerminalEvent.Failure -> workDataOf(
            KEY_KIND to KIND_FAILURE,
            KEY_WORK_ID to event.workId,
            KEY_OPERATION_TYPE to event.operationType.name,
            KEY_MESSAGE to event.message,
            KEY_PIN_REFUSED to event.pinRefused,
            KEY_PIN_REFUSED_RESOURCE_ID to (event.pinRefusedResourceId ?: NO_RESOURCE_ID),
        )
        is BrowseFileTransferTerminalEvent.AuthenticationRequired -> workDataOf(
            KEY_KIND to KIND_AUTH,
            KEY_WORK_ID to event.workId,
            KEY_OPERATION_TYPE to event.operationType.name,
            KEY_PROVIDER to event.provider,
            KEY_MESSAGE to event.message,
        )
        is BrowseFileTransferTerminalEvent.PermissionRequired -> workDataOf(
            KEY_KIND to KIND_PERMISSION,
            KEY_WORK_ID to event.workId,
            KEY_OPERATION_TYPE to event.operationType.name,
        )
        is BrowseFileTransferTerminalEvent.Cancelled -> workDataOf(
            KEY_KIND to KIND_CANCELLED,
            KEY_WORK_ID to event.workId,
            KEY_OPERATION_TYPE to event.operationType.name,
        )
    }

    @Suppress("LongParameterList")
    private fun encodeOutcomeFallback(
        kind: String,
        event: BrowseFileTransferTerminalEvent,
        processedCount: Int,
        skippedCount: Int,
        skippedNames: List<String>,
        destinationName: String?,
        pinRefused: Boolean = false,
        pinRefusedResourceId: Long? = null,
    ): Data = workDataOf(
        KEY_KIND to kind,
        KEY_WORK_ID to event.workId,
        KEY_OPERATION_TYPE to event.operationType.name,
        KEY_PROCESSED_COUNT to processedCount,
        KEY_SKIPPED_COUNT to skippedCount,
        KEY_SKIPPED_NAMES to skippedNames.take(TransferSkipSummary.MAX_LISTED_NAMES).toTypedArray(),
        KEY_DESTINATION_NAME to destinationName,
        KEY_PIN_REFUSED to pinRefused,
        KEY_PIN_REFUSED_RESOURCE_ID to (pinRefusedResourceId ?: NO_RESOURCE_ID),
    )

    fun decodeTerminalFallback(data: Data): BrowseFileTransferTerminalEvent? {
        val workId = data.getString(KEY_WORK_ID) ?: return null
        val operationType = data.getString(KEY_OPERATION_TYPE)?.let(FileOperationType::valueOf) ?: return null
        return when (data.getString(KEY_KIND)) {
            KIND_SUCCESS -> BrowseFileTransferTerminalEvent.Success(
                workId = workId,
                operationType = operationType,
                processedCount = data.getInt(KEY_PROCESSED_COUNT, 0),
                undoOperation = null,
                skippedCount = data.getInt(KEY_SKIPPED_COUNT, 0),
                skippedNames = data.getStringArray(KEY_SKIPPED_NAMES)?.toList().orEmpty(),
                destinationName = data.getString(KEY_DESTINATION_NAME),
            )
            KIND_PARTIAL -> BrowseFileTransferTerminalEvent.PartialSuccess(
                workId = workId,
                operationType = operationType,
                processedCount = data.getInt(KEY_PROCESSED_COUNT, 0),
                failedCount = 0,
                details = null,
                undoOperation = null,
                skippedCount = data.getInt(KEY_SKIPPED_COUNT, 0),
                skippedNames = data.getStringArray(KEY_SKIPPED_NAMES)?.toList().orEmpty(),
                destinationName = data.getString(KEY_DESTINATION_NAME),
                pinRefused = data.getBoolean(KEY_PIN_REFUSED, false),
                pinRefusedResourceId = data.getLong(KEY_PIN_REFUSED_RESOURCE_ID, NO_RESOURCE_ID)
                    .takeIf { it != NO_RESOURCE_ID },
            )
            KIND_FAILURE -> BrowseFileTransferTerminalEvent.Failure(
                workId = workId,
                operationType = operationType,
                message = data.getString(KEY_MESSAGE).orEmpty(),
                pinRefused = data.getBoolean(KEY_PIN_REFUSED, false),
                pinRefusedResourceId = data.getLong(KEY_PIN_REFUSED_RESOURCE_ID, NO_RESOURCE_ID)
                    .takeIf { it != NO_RESOURCE_ID },
            )
            KIND_AUTH -> BrowseFileTransferTerminalEvent.AuthenticationRequired(
                workId = workId,
                operationType = operationType,
                provider = data.getString(KEY_PROVIDER).orEmpty(),
                message = data.getString(KEY_MESSAGE),
            )
            KIND_PERMISSION -> BrowseFileTransferTerminalEvent.PermissionRequired(
                workId = workId,
                operationType = operationType,
                pendingIntent = null,
            )
            KIND_CANCELLED -> BrowseFileTransferTerminalEvent.Cancelled(workId, operationType)
            else -> null
        }
    }
}
