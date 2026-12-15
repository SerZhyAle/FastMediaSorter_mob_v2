package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortUndoRecord
import com.sza.fastmediasorter.domain.model.autosort.AutoSortUndoResult
import com.sza.fastmediasorter.domain.mutation.MutationRecorder
import com.sza.fastmediasorter.domain.repository.AutoSortTransferGateway
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.RefreshResourceFileCountsUseCase
import timber.log.Timber
import javax.inject.Inject

/** Reverses a completed auto-sort batch (moves files back or deletes created copies). */
class UndoAutoSortBatchUseCase @Inject constructor(
    private val transferGateway: AutoSortTransferGateway,
    private val resourceRepository: ResourceRepository,
    private val mutationRecorder: MutationRecorder,
    private val refreshResourceFileCountsUseCase: RefreshResourceFileCountsUseCase,
) {
    @Suppress("TooGenericExceptionCaught")
    suspend operator fun invoke(records: List<AutoSortUndoRecord>): AutoSortUndoResult {
        if (records.isEmpty()) return AutoSortUndoResult(restoredCount = 0, errors = emptyList())
        var restored = 0
        val errors = mutableListOf<String>()
        val touchedResourceIds = mutableSetOf<Long>()

        for (record in records.asReversed()) {
            try {
                when (record.action) {
                    AutoSortAction.MOVE -> {
                        val parentDir = record.sourcePath.substringBeforeLast('/')
                        val desiredName = record.sourcePath.substringAfterLast('/')
                        val safeName = transferGateway.findFreeName(parentDir, desiredName)
                            .getOrDefault(desiredName)
                        val restorePath = "${parentDir.trimEnd('/')}/$safeName"
                        transferGateway.moveFileToPath(record.destPath, restorePath).getOrThrow()
                        val srcRes = resourceRepository.getResourceById(record.sourceResourceId)
                        val dstRes = resourceRepository.getResourceById(record.targetResourceId)
                        if (srcRes != null && dstRes != null) {
                            mutationRecorder.recordMove(
                                srcResourceId = dstRes.id,
                                srcResourceType = dstRes.type,
                                srcRawPath = record.destPath,
                                dstResourceId = srcRes.id,
                                dstResourceType = srcRes.type,
                                dstRawPath = restorePath,
                            )
                        }
                    }
                    AutoSortAction.COPY -> {
                        transferGateway.deleteFile(record.destPath).getOrThrow()
                        val dstRes = resourceRepository.getResourceById(record.targetResourceId)
                        if (dstRes != null) {
                            mutationRecorder.recordDelete(dstRes.id, record.destPath, dstRes.type)
                        }
                    }
                }
                restored++
                touchedResourceIds.add(record.sourceResourceId)
                touchedResourceIds.add(record.targetResourceId)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.w(e, "UndoAutoSortBatch: failed for %s", record.destPath)
                errors.add("${record.destPath.substringAfterLast('/')}: ${e.message ?: "Undo failed"}")
            }
        }

        if (touchedResourceIds.isNotEmpty()) {
            refreshResourceFileCountsUseCase(touchedResourceIds)
        }
        return AutoSortUndoResult(restoredCount = restored, errors = errors)
    }
}
