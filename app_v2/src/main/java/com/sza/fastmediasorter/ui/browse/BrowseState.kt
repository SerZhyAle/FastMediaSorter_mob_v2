package com.sza.fastmediasorter.ui.browse

import androidx.lifecycle.SavedStateHandle
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.UndoOperation
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class BrowseState(
    val resource: MediaResource? = null,
    val mediaFiles: List<MediaFile> = emptyList(),
    val totalFileCount: Int? = null, // Total count (null if not yet calculated)
    // S1584: files that exist but the active size filter removed. Lets the empty state say why the
    // list is empty instead of asserting the folder was checked and holds nothing.
    val filteredOutCount: Int = 0,
    // S1696: files that exist but a globally switched-off media type removed. The resource still has
    // the type checked, so without this the empty state could not point at the setting responsible.
    val typeGatedOutCount: Int = 0,
    val selectedFiles: Set<String> = emptySet(),
    val lastSelectedPath: String? = null,
    val sortMode: SortMode = SortMode.NAME_ASC,
    val displayMode: DisplayMode = DisplayMode.LIST,
    val filter: FileFilter? = null,
    val lastOperation: UndoOperation? = null,
    val undoOperationTimestamp: Long? = null, // Timestamp when undo operation was saved (for expiry check)
    val loadingProgress: Int = 0, // Number of files found during scan (0 = not scanning)
    val isSorting: Boolean = false, // True while in-memory sort is running (shows "Sorting..")
    val isCloudResource: Boolean = false, // True for cloud resources (to show animated dots)
    val isScanCancellable: Boolean = false, // True when STOP should be visible for the active scan
    val useCompactElements: Boolean = false, // True if global compact mode is enabled
    val extractionState: ExtractionState = ExtractionState(),
    // Subfolder navigation state
    val currentPath: String? = null, // Current browsed path (null = root of resource)
    val pathStack: List<String> = emptyList(), // Stack of visited paths for back navigation
    val isSubfolderMode: Boolean = false, // True when subfolder navigation is enabled
    // S0906: real display name at each depth, parallel to currentPath/pathStack - a path
    // segment is not a folder name for cloud resources (opaque provider id), so the name
    // must be tracked alongside the path instead of re-derived from it.
    val currentFolderName: String? = null,
    val folderNameStack: List<String> = emptyList(),
    // Normalized folder key matching the currently published mediaFiles list.
    val mediaFilesPath: String? = null,
    // Child folder left via Back/Up/breadcrumb, highlighted without activating multi-select.
    val returnedFolderPath: String? = null,
    val pendingFolderScrollRestore: PendingFolderScrollRestore? = null,
    // Keeps unreachable folder state visible above a preserved list until connection recovers.
    val unreachableState: BrowseUnreachableState? = null,
)

data class FolderScrollPosition(
    val firstVisiblePosition: Int = 0,
    val topOffsetPx: Int = 0,
    val anchorPath: String? = null,
    val returnedFolderPath: String? = null,
)

data class PendingFolderScrollRestore(
    val folderKey: String,
    val position: FolderScrollPosition,
    val requestId: Long,
)

internal fun normalizeBrowseFolderKey(path: String?): String? {
    if (path.isNullOrBlank()) return null
    return path.trimEnd('/').ifEmpty { "/" }
}

/** Per-folder scroll positions and returned-folder state backed by an optional [SavedStateHandle]. */
internal class BrowseFolderScrollStore {
    private val positions = ConcurrentHashMap<String, FolderScrollPosition>()
    private val requestSeq = AtomicLong(0L)
    private var savedStateHandle: SavedStateHandle? = null

    fun attach(handle: SavedStateHandle): String? {
        savedStateHandle = handle
        val entries = handle.get<ArrayList<String>>(KEY_FOLDER_SCROLL_POSITIONS).orEmpty()
        for (raw in entries) {
            val parts = raw.split(SCROLL_ENTRY_DELIMITER)
            if (parts.size == SERIALIZED_FIELD_COUNT && parts[0].isNotEmpty()) {
                positions[parts[0]] = FolderScrollPosition(
                    firstVisiblePosition = parts[1].toIntOrNull() ?: 0,
                    topOffsetPx = parts[2].toIntOrNull() ?: 0,
                    anchorPath = parts[3].ifEmpty { null },
                    returnedFolderPath = parts[4].ifEmpty { null }
                )
            }
        }
        return handle.get<String>(KEY_RETURNED_FOLDER_PATH)
    }

    fun save(rawPath: String?, position: FolderScrollPosition, activeReturnedPath: String?) {
        val key = normalizeBrowseFolderKey(rawPath) ?: return
        val existing = positions[key]
        positions[key] = position.copy(
            firstVisiblePosition = position.firstVisiblePosition.coerceAtLeast(0),
            returnedFolderPath = position.returnedFolderPath ?: existing?.returnedFolderPath
        )
        persist(activeReturnedPath)
    }

    fun get(rawPath: String?): FolderScrollPosition? {
        val key = normalizeBrowseFolderKey(rawPath) ?: return null
        return positions[key]
    }

    fun recordParentOnDescend(
        parentPath: String,
        childPath: String,
        parentScrollPosition: FolderScrollPosition?
    ) {
        val parentKey = normalizeBrowseFolderKey(parentPath) ?: return
        val normalizedChild = normalizeBrowseFolderKey(childPath)
        val base = parentScrollPosition ?: positions[parentKey] ?: FolderScrollPosition()
        positions[parentKey] = base.copy(
            firstVisiblePosition = base.firstVisiblePosition.coerceAtLeast(0),
            returnedFolderPath = normalizedChild
        )
    }

    fun buildParentRestore(parentPath: String?, leavingPath: String?): PendingFolderScrollRestore? {
        val parentKey = normalizeBrowseFolderKey(parentPath) ?: return null
        val existing = positions[parentKey]
        val normalizedLeaving = normalizeBrowseFolderKey(leavingPath)
        val position = (existing ?: FolderScrollPosition()).copy(
            returnedFolderPath = normalizedLeaving ?: existing?.returnedFolderPath
        )
        positions[parentKey] = position
        persist(position.returnedFolderPath)
        return PendingFolderScrollRestore(
            folderKey = parentKey,
            position = position,
            requestId = requestSeq.incrementAndGet()
        )
    }

    fun buildChildReset(childPath: String): PendingFolderScrollRestore? {
        persist(returnedFolderPath = null)
        return normalizeBrowseFolderKey(childPath)?.let {
            PendingFolderScrollRestore(it, FolderScrollPosition(), requestSeq.incrementAndGet())
        }
    }

    fun buildReloadRestore(
        rawPath: String?,
        currentScrollPosition: FolderScrollPosition?,
        currentReturnedPath: String?
    ): PendingFolderScrollRestore? {
        val targetKey = normalizeBrowseFolderKey(rawPath) ?: return null
        if (currentScrollPosition != null) {
            save(targetKey, currentScrollPosition, currentReturnedPath)
        }
        val saved = positions[targetKey]
        val activeReturned = currentReturnedPath ?: saved?.returnedFolderPath
        return if (saved == null && activeReturned == null) {
            null
        } else {
            val position = (saved ?: FolderScrollPosition()).copy(returnedFolderPath = activeReturned)
            PendingFolderScrollRestore(
                folderKey = targetKey,
                position = position,
                requestId = requestSeq.incrementAndGet()
            )
        }
    }

    fun clear() {
        positions.clear()
        persist(returnedFolderPath = null)
    }

    fun persist(returnedFolderPath: String?) {
        val handle = savedStateHandle ?: return
        val serialized = ArrayList<String>(positions.size)
        for ((key, pos) in positions) {
            serialized.add(
                listOf(
                    key,
                    pos.firstVisiblePosition.toString(),
                    pos.topOffsetPx.toString(),
                    pos.anchorPath.orEmpty(),
                    pos.returnedFolderPath.orEmpty()
                ).joinToString(SCROLL_ENTRY_DELIMITER)
            )
        }
        handle[KEY_FOLDER_SCROLL_POSITIONS] = serialized
        handle[KEY_RETURNED_FOLDER_PATH] = returnedFolderPath
    }

    companion object {
        internal const val KEY_FOLDER_SCROLL_POSITIONS = "browse_folder_scroll_positions"
        internal const val KEY_RETURNED_FOLDER_PATH = "browse_returned_folder_path"
        private const val SCROLL_ENTRY_DELIMITER = "\u0000"
        private const val SERIALIZED_FIELD_COUNT = 5
    }
}

data class BrowseUnreachableState(
    val message: String,
    val driveRecoveryAdvice: String? = null,
    val isPcCompanion: Boolean = false,
    val alertDismissed: Boolean = false,
)

data class ExtractionState(
    val isExtracting: Boolean = false,
    val currentEntry: String = "",
    val progressPercent: Int = 0,
    val doneEntries: Int = 0,
    val totalEntries: Int = 0,
    val targetPath: String = ""
)
