package com.sza.fastmediasorter.domain.model

/**
 * What a soft-delete undo did with one file; [Restored.isLocalFile] tells a caller whether it can build
 * a list row from a `File`.
 */
sealed interface TrashRestoreOutcome {
    data class Restored(val restoredPath: String, val isLocalFile: Boolean) : TrashRestoreOutcome
    data object NotFound : TrashRestoreOutcome
    data object TargetOccupied : TrashRestoreOutcome
    data object Failed : TrashRestoreOutcome
}
