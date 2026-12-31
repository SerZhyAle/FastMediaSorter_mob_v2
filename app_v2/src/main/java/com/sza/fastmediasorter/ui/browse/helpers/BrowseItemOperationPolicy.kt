package com.sza.fastmediasorter.ui.browse.helpers

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.SystemFolderPolicy

/**
 * Operations a browse row can offer. [SELECT] is the row's participation in multi-selection;
 * the rest map to the entries of the per-row menu and the row's direct action buttons.
 */
enum class BrowseItemOperation {
    SELECT,
    COPY,
    MOVE,
    RENAME,
    DELETE,
    FAVORITE,
    OPEN_IN_PLAYER,
    SEND_TO,
    INFO,
    EXTRACT_ARCHIVE,
    REORDER,
}

/**
 * S1325: the single answer to "does this row support this operation".
 *
 * Callers must not re-derive the answer from [MediaFile.isDirectory] inline. The reported defect
 * came from exactly that: the row binder hid the checkbox and the overflow button for a directory
 * while the selection store, the menu builder and the transfer layer all accepted directories, so
 * "select all" could reach a state the user could not reach by hand.
 *
 * A directory is refused only where the operation needs a single media file:
 * [BrowseItemOperation.FAVORITE] and [BrowseItemOperation.OPEN_IN_PLAYER] target one playable item,
 * [BrowseItemOperation.SEND_TO] stages file URIs for an outbound intent, [BrowseItemOperation.INFO]
 * reads single-file metadata, and [BrowseItemOperation.EXTRACT_ARCHIVE] needs an archive file.
 * Everything else - selection, copy, move, rename, delete, manual reordering - applies to a folder
 * exactly as it applies to a file. Resource-level gates (writability, settings toggles) stay with
 * the caller; this policy answers only the item-type question.
 *
 * Windows system and hidden folders ([SystemFolderPolicy.isSystemFolder]) additionally refuse
 * [BrowseItemOperation.MOVE], [BrowseItemOperation.RENAME], and [BrowseItemOperation.DELETE] so a
 * single mistaken tap on a remote drive cannot damage the other computer.
 */
object BrowseItemOperationPolicy {

    private val DIRECTORY_OPERATIONS = setOf(
        BrowseItemOperation.SELECT,
        BrowseItemOperation.COPY,
        BrowseItemOperation.MOVE,
        BrowseItemOperation.RENAME,
        BrowseItemOperation.DELETE,
        BrowseItemOperation.REORDER,
    )

    private val SYSTEM_DIRECTORY_OPERATIONS = setOf(
        BrowseItemOperation.SELECT,
        BrowseItemOperation.COPY,
        BrowseItemOperation.REORDER,
    )

    fun supports(operation: BrowseItemOperation, file: MediaFile): Boolean = when {
        !file.isDirectory -> true
        SystemFolderPolicy.isSystemFolder(file) -> operation in SYSTEM_DIRECTORY_OPERATIONS
        else -> operation in DIRECTORY_OPERATIONS
    }

    fun isSelectable(file: MediaFile): Boolean = supports(BrowseItemOperation.SELECT, file)

    /**
     * S2533: extraction needs a zip specifically, not any archive. Lives here beside the other
     * item-type questions so the overflow menu and the swipe resolver share one definition instead
     * of each carrying a predicate that can drift.
     */
    fun isZipArchive(file: MediaFile): Boolean =
        file.type == MediaType.BINARY_ARCHIVE &&
            file.name.substringAfterLast('.', "").equals("zip", ignoreCase = true)
}
