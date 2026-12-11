package com.sza.fastmediasorter.ui.browse.selection

import androidx.lifecycle.SavedStateHandle
import com.sza.fastmediasorter.domain.model.MediaFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import timber.log.Timber

/**
 * Manages file selection state for BrowseViewModel.
 * Handles single selection, range selection, select all, and clear operations.
 * 
 * Performance: O(1) for single operations, O(n) for range selection where n = range size.
 */
class BrowseSelectionManager(private val savedStateHandle: SavedStateHandle) {

    private val _selectionState = MutableStateFlow(SelectionState())
    val selectionState: StateFlow<SelectionState> = _selectionState.asStateFlow()

    data class SelectionState(
        val selectedFiles: Set<String> = emptySet(),
        val lastSelectedPath: String? = null
    )

    // Selection saved before the process died, held until the folder is listed again.
    private var restorable: SelectionState? =
        savedStateHandle.get<ArrayList<String>>(KEY_SELECTED_PATHS)?.let { paths ->
            SelectionState(paths.toSet(), savedStateHandle.get<String>(KEY_LAST_PATH))
        }

    /**
     * Apply the selection saved before process death, once. Waits for the first non-empty listing and
     * keeps only the paths present in it: a file that is not on screen must never stay selected.
     * A selection made by the user in the meantime wins.
     */
    suspend fun restoreSavedSelection(listings: Flow<List<MediaFile>>) {
        if (restorable == null) return
        val listed = listings.first { it.isNotEmpty() }.mapTo(HashSet()) { it.path }
        val saved = restorable ?: return
        val present = saved.selectedFiles.filterTo(LinkedHashSet()) { it in listed }
        publish(SelectionState(present, saved.lastSelectedPath?.takeIf { it in present }))
    }

    private fun publish(next: SelectionState) {
        restorable = null
        _selectionState.value = next
        // Saved state crosses a Binder transaction with a process-wide size limit. An oversized
        // selection is dropped whole, because a restored part could pass for all of it before a delete.
        if (next.selectedFiles.isNotEmpty() && next.selectedFiles.sumOf { it.length } <= MAX_SAVED_CHARS) {
            savedStateHandle[KEY_SELECTED_PATHS] = ArrayList(next.selectedFiles)
            savedStateHandle[KEY_LAST_PATH] = next.lastSelectedPath
        } else {
            savedStateHandle.remove<ArrayList<String>>(KEY_SELECTED_PATHS)
            savedStateHandle.remove<String>(KEY_LAST_PATH)
        }
    }

    /**
     * Toggle selection for a single file.
     * If file is selected, deselect it. If not selected, select it.
     * 
     * @param filePath Path of file to toggle
     */
    fun toggleSelection(filePath: String) {
        val current = _selectionState.value
        val newSelected = current.selectedFiles.toMutableSet()
        
        if (filePath in newSelected) {
            newSelected.remove(filePath)
        } else {
            newSelected.add(filePath)
        }

        publish(
            SelectionState(
                selectedFiles = newSelected,
                lastSelectedPath = filePath
            )
        )
    }

    /**
     * Select range of files from last selected to current file.
     * Used for Shift+Click behavior.
     * 
     * @param filePath Path of current file
     * @param mediaFiles Complete list of files for index calculation
     */
    fun selectRange(filePath: String, mediaFiles: List<MediaFile>) {
        val current = _selectionState.value
        val lastPath = current.lastSelectedPath
        
        // If no file was selected before, just select this file
        if (lastPath == null || current.selectedFiles.isEmpty()) {
            publish(SelectionState(selectedFiles = setOf(filePath), lastSelectedPath = filePath))
            return
        }
        
        // Find indices of last selected and current file
        val currentIndex = mediaFiles.indexOfFirst { it.path == filePath }
        val lastIndex = mediaFiles.indexOfFirst { it.path == lastPath }
        
        if (currentIndex == -1 || lastIndex == -1) {
            Timber.w("selectRange: File not found in list: current=$currentIndex, last=$lastIndex")
            return
        }
        
        // Select all files between last and current (inclusive)
        val startIndex = minOf(currentIndex, lastIndex)
        val endIndex = maxOf(currentIndex, lastIndex)
        
        val newSelected = current.selectedFiles.toMutableSet()
        for (i in startIndex..endIndex) {
            newSelected.add(mediaFiles[i].path)
        }
        
        Timber.d("selectRange: from $lastIndex to $currentIndex, selected ${newSelected.size} files")

        publish(SelectionState(selectedFiles = newSelected, lastSelectedPath = filePath))
    }

    /**
     * Clear all selections.
     */
    fun clearSelection() {
        publish(SelectionState())
    }
    
    /**
     * Select all files from the provided list.
     * 
     * @param mediaFiles Complete list of files to select
     */
    fun selectAll(mediaFiles: List<MediaFile>) {
        val allPaths = mediaFiles.map { it.path }.toSet()
        publish(SelectionState(selectedFiles = allPaths, lastSelectedPath = allPaths.lastOrNull()))
    }
    
    /**
     * Update selection after files are removed from the list.
     * Removes deleted file paths from selection.
     * 
     * @param removedPaths Paths of files that were removed
     */
    fun onFilesRemoved(removedPaths: List<String>) {
        val current = _selectionState.value
        if (current.selectedFiles.isEmpty()) return
        
        val newSelected = current.selectedFiles - removedPaths.toSet()
        publish(current.copy(selectedFiles = newSelected))
    }
    
    /**
     * Update selection after a file is renamed/moved.
     * Updates path in selection if the file was selected.
     * 
     * @param oldPath Original file path
     * @param newPath New file path after rename/move
     */
    fun onFilePathChanged(oldPath: String, newPath: String) {
        val current = _selectionState.value
        if (oldPath !in current.selectedFiles) return
        
        val newSelected = current.selectedFiles - oldPath + newPath
        publish(current.copy(selectedFiles = newSelected))
    }
    
    /**
     * Check if a file is currently selected.
     * 
     * @param filePath Path to check
     * @return true if file is selected
     */
    fun isSelected(filePath: String): Boolean {
        return filePath in _selectionState.value.selectedFiles
    }
    
    /**
     * Get count of currently selected files.
     */
    fun getSelectionCount(): Int {
        return _selectionState.value.selectedFiles.size
    }

    private companion object {
        const val KEY_SELECTED_PATHS = "browse_selected_paths"
        const val KEY_LAST_PATH = "browse_last_selected_path"

        // Two bytes per char in the parcel, so about 100 KB of the transaction budget.
        const val MAX_SAVED_CHARS = 50_000
    }
}
