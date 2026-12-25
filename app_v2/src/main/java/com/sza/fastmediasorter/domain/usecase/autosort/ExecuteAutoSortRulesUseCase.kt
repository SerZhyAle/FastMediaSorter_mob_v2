package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortExecutionResult
import com.sza.fastmediasorter.domain.model.autosort.AutoSortIssueCode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortPreviewItem
import com.sza.fastmediasorter.domain.model.autosort.AutoSortProgress
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRenamedEntry
import com.sza.fastmediasorter.domain.model.autosort.AutoSortUndoRecord
import com.sza.fastmediasorter.domain.model.autosort.AutoSortValidationIssue
import com.sza.fastmediasorter.domain.mutation.MutationRecorder
import com.sza.fastmediasorter.domain.repository.AutoSortTransferGateway
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.RefreshResourceFileCountsUseCase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import javax.inject.Inject

/**
 * Applies a confirmed [AutoSortPreviewItem] batch (or runs all rules headlessly for a schedule),
 * guaranteeing counter-suffix conflict renaming, mutation recording, and undo records.
 */
class ExecuteAutoSortRulesUseCase @Inject constructor(
    private val previewAutoSortRulesUseCase: PreviewAutoSortRulesUseCase,
    private val resourceRepository: ResourceRepository,
    private val transferGateway: AutoSortTransferGateway,
    private val mutationRecorder: MutationRecorder,
    private val refreshResourceFileCountsUseCase: RefreshResourceFileCountsUseCase,
) {
    /** Headless entry point used by Scheduled Operations (bypasses interactive PIN prompts). */
    suspend fun executeAllForSource(sourceResourceId: Long): AutoSortExecutionResult {
        val preview = previewAutoSortRulesUseCase(
            sourceResourceId = sourceResourceId,
            singleRuleId = null,
            sourcePinUnlocked = false,
        )
        preview.blockingIssue?.let { issue ->
            return AutoSortExecutionResult(
                movedCount = 0,
                copiedCount = 0,
                targetFolderCount = 0,
                renamedItems = emptyList(),
                errors = emptyList(),
                undoRecords = emptyList(),
                blockingIssue = issue,
            )
        }
        return invoke(sourceResourceId = sourceResourceId, items = preview.items)
    }

    @Suppress("TooGenericExceptionCaught")
    suspend operator fun invoke(
        sourceResourceId: Long,
        items: List<AutoSortPreviewItem>,
        onProgress: suspend (AutoSortProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): AutoSortExecutionResult {
        val selectedItems = items.filter { it.selected }
        val source = if (selectedItems.isNotEmpty()) {
            resourceRepository.getResourceById(sourceResourceId)
        } else {
            null
        }
        return when {
            selectedItems.isEmpty() -> emptyResult()
            source == null -> emptyResult(
                blockingIssue = AutoSortValidationIssue(AutoSortIssueCode.SOURCE_MISSING, ""),
            )
            else -> runBatch(source, selectedItems, onProgress, isCancelled)
        }
    }

    private suspend fun runBatch(
        source: MediaResource,
        selectedItems: List<AutoSortPreviewItem>,
        onProgress: suspend (AutoSortProgress) -> Unit,
        isCancelled: () -> Boolean,
    ): AutoSortExecutionResult {
        val targetResources = mutableMapOf<Long, MediaResource>()
        selectedItems.map { it.targetResourceId }.distinct().forEach { id ->
            resourceRepository.getResourceById(id)?.let { targetResources[id] = it }
        }

        val state = ExecutionAccumulator()
        val ensuredDirs = mutableSetOf<String>()

        for ((index, item) in selectedItems.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (isCancelled()) {
                state.cancelled = true
                break
            }
            onProgress(AutoSortProgress(index + 1, selectedItems.size, item.file.name))
            processSingleItem(source, item, targetResources[item.targetResourceId], ensuredDirs, state)
        }

        if (state.totalMovedOrCopied > 0) {
            val touchedIds = buildSet {
                add(source.id)
                addAll(state.undoRecords.map { it.targetResourceId })
            }
            refreshResourceFileCountsUseCase(touchedIds)
        }

        return AutoSortExecutionResult(
            movedCount = state.movedCount,
            copiedCount = state.copiedCount,
            targetFolderCount = state.touchedDirs.size,
            renamedItems = state.renamedItems,
            errors = state.errors,
            undoRecords = state.undoRecords,
            cancelled = state.cancelled,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun processSingleItem(
        source: MediaResource,
        item: AutoSortPreviewItem,
        target: MediaResource?,
        ensuredDirs: MutableSet<String>,
        state: ExecutionAccumulator,
    ) {
        if (target == null) {
            state.errors.add("Target resource unavailable for ${item.file.name}")
            return
        }
        try {
            if (item.targetDirectoryPath !in ensuredDirs) {
                val basePath = target.path.trimEnd('/')
                val relative = item.targetDirectoryPath
                    .removePrefix(basePath)
                    .trim('/')
                    .split('/')
                    .filter { it.isNotEmpty() }
                transferGateway.ensureDirectoryChain(basePath, relative).getOrThrow()
                ensuredDirs.add(item.targetDirectoryPath)
            }

            // Re-resolve free name at write time so concurrent disk changes never cause overwrites.
            val finalName = transferGateway.findFreeName(item.targetDirectoryPath, item.file.name)
                .getOrElse { item.plannedFileName }
            val destPath = "${item.targetDirectoryPath.trimEnd('/')}/$finalName"
            val result = when (item.action) {
                AutoSortAction.MOVE -> transferGateway.moveFileToPath(item.file.path, destPath)
                AutoSortAction.COPY -> transferGateway.copyFileToPath(item.file.path, destPath)
            }
            val writtenPath = result.getOrThrow()

            state.touchedDirs.add(item.targetDirectoryPath)
            if (finalName != item.file.name) {
                state.renamedItems.add(
                    AutoSortRenamedEntry(
                        originalName = item.file.name,
                        finalName = finalName,
                        destinationFolder = item.displayDestinationFolder,
                    )
                )
            }
            state.undoRecords.add(
                AutoSortUndoRecord(
                    action = item.action,
                    sourcePath = item.file.path,
                    destPath = writtenPath,
                    sourceResourceId = source.id,
                    targetResourceId = target.id,
                    sourceName = item.file.name,
                )
            )
            when (item.action) {
                AutoSortAction.MOVE -> {
                    state.movedCount++
                    mutationRecorder.recordMove(
                        srcResourceId = source.id,
                        srcResourceType = source.type,
                        srcRawPath = item.file.path,
                        dstResourceId = target.id,
                        dstResourceType = target.type,
                        dstRawPath = writtenPath,
                    )
                }
                AutoSortAction.COPY -> state.copiedCount++
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "ExecuteAutoSortRules: failed on %s", item.file.name)
            state.errors.add("${item.file.name}: ${e.message ?: "Transfer failed"}")
        }
    }

    private fun emptyResult(blockingIssue: AutoSortValidationIssue? = null) = AutoSortExecutionResult(
        movedCount = 0,
        copiedCount = 0,
        targetFolderCount = 0,
        renamedItems = emptyList(),
        errors = emptyList(),
        undoRecords = emptyList(),
        blockingIssue = blockingIssue,
    )

    private class ExecutionAccumulator {
        var movedCount = 0
        var copiedCount = 0
        var cancelled = false
        val touchedDirs = mutableSetOf<String>()
        val renamedItems = mutableListOf<AutoSortRenamedEntry>()
        val errors = mutableListOf<String>()
        val undoRecords = mutableListOf<AutoSortUndoRecord>()
        val totalMovedOrCopied: Int get() = movedCount + copiedCount
    }
}
