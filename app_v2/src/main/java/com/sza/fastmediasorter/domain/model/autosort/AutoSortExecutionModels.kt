package com.sza.fastmediasorter.domain.model.autosort

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource

/** Plain-language issue preventing rule preview or execution without making partial moves. */
enum class AutoSortIssueCode {
    SOURCE_MISSING,
    SOURCE_READ_ONLY,
    SOURCE_PIN_LOCKED,
    SOURCE_OFFLINE,
    TARGET_MISSING,
    TARGET_READ_ONLY,
    TARGET_PIN_LOCKED,
    TARGET_OFFLINE,
    NO_ENABLED_RULES,
}

/** Describes a pre-flight blocker on source or target folder. */
data class AutoSortValidationIssue(
    val code: AutoSortIssueCode,
    val resourceName: String,
)

/** Planned action for a single file shown in the dry-run preview. */
data class AutoSortPreviewItem(
    val file: MediaFile,
    val ruleId: Long,
    val ruleName: String,
    val action: AutoSortAction,
    val targetResourceId: Long,
    val targetResourceName: String,
    val targetDirectoryPath: String,
    val displayDestinationFolder: String,
    val plannedFileName: String,
    val isRenamedOnConflict: Boolean,
    val selected: Boolean = true,
)

/** Result of evaluating rules against a source folder in dry-run mode. */
data class AutoSortPreview(
    val sourceResource: MediaResource?,
    val items: List<AutoSortPreviewItem>,
    val targetFolderCount: Int,
    val blockingIssue: AutoSortValidationIssue? = null,
)

/** Records a file that received a counter suffix because its original name already existed. */
data class AutoSortRenamedEntry(
    val originalName: String,
    val finalName: String,
    val destinationFolder: String,
)

/** Reversible record for a single moved or copied file in an auto-sort batch. */
data class AutoSortUndoRecord(
    val action: AutoSortAction,
    val sourcePath: String,
    val destPath: String,
    val sourceResourceId: Long,
    val targetResourceId: Long,
    /** Display name before the batch; a document URI does not end in the file name. */
    val sourceName: String = sourcePath.substringAfterLast('/'),
)

/** Progress snapshot emitted while applying a confirmed preview batch. */
data class AutoSortProgress(
    val currentIndex: Int,
    val totalCount: Int,
    val currentFileName: String,
)

/** Outcome summary after executing an auto-sort batch. */
data class AutoSortExecutionResult(
    val movedCount: Int,
    val copiedCount: Int,
    val targetFolderCount: Int,
    val renamedItems: List<AutoSortRenamedEntry>,
    val errors: List<String>,
    val undoRecords: List<AutoSortUndoRecord>,
    val blockingIssue: AutoSortValidationIssue? = null,
    val cancelled: Boolean = false,
    // A run without a screen stopped: Android would not let it delete an original.
    val permissionRequired: Boolean = false,
) {
    val totalProcessed: Int get() = movedCount + copiedCount
}

/** Result of reversing an auto-sort batch. */
data class AutoSortUndoResult(
    val restoredCount: Int,
    val errors: List<String>,
)
