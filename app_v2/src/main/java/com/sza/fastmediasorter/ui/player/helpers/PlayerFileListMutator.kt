package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.ui.player.PlayerViewModel.PlayerEvent
import com.sza.fastmediasorter.ui.player.PlayerViewModel.PlayerState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Edits the player's in-memory file list after the user created, moved, renamed, deleted or
 * (un)favorited a file, keeping currentIndex on a valid entry and the resume state current.
 */
class PlayerFileListMutator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val favoritesUseCase: FavoritesUseCase,
    private val stateFlow: StateFlow<PlayerState>,
    private val updateState: ((PlayerState) -> PlayerState) -> Unit,
    private val sendEvent: (PlayerEvent) -> Unit,
    private val saveResumeState: () -> Unit,
) {

    fun onFileCreatedInCurrentDirectory(newFile: MediaFile) {
        val currentFiles = stateFlow.value.files.toMutableList()
        val insertAt = (stateFlow.value.currentIndex + 1).coerceAtMost(currentFiles.size)
        currentFiles.add(insertAt, newFile)
        updateState { it.copy(files = currentFiles, currentIndex = insertAt) }
    }

    fun onFileMoved(path: String) {
        val resource = stateFlow.value.resource ?: return
        val updatedFiles = stateFlow.value.files.toMutableList()
        val index = updatedFiles.indexOfFirst { it.path == path }
        if (index == -1) return

        updatedFiles.removeAt(index)
        MediaFilesCacheManager.removeFile(resource.id, path)
        val movedMessage = PlayerEvent.ShowMessage(context.getString(R.string.player_file_moved))
        if (updatedFiles.isEmpty()) {
            sendEvent(movedMessage)
            sendEvent(PlayerEvent.FinishActivity)
        } else {
            // The entry after the moved one slides into its index; moving the last entry wraps to the first.
            val newIndex = if (index >= updatedFiles.size) 0 else index
            updateState { it.copy(files = updatedFiles, currentIndex = newIndex) }
            saveResumeState()
            sendEvent(movedMessage)
        }
    }

    fun refreshCurrentFileInfo() {
        scope.launch {
            runCatching {
                val currentFile = stateFlow.value.currentFile ?: return@launch
                val updatedSize = refreshedSize(currentFile)
                val updatedFiles = stateFlow.value.files.toMutableList()
                val currentIndex = stateFlow.value.currentIndex
                if (currentIndex in updatedFiles.indices) {
                    updatedFiles[currentIndex] = currentFile.copy(size = updatedSize)
                    updateState { it.copy(files = updatedFiles) }
                    Timber.d("PlayerViewModel: Refreshed file size ${currentFile.size} -> $updatedSize")
                }
            }.onFailure { it.errorUnlessCancellation("Failed to refresh file info") }
        }
    }

    // A changed size is what invalidates the Glide cache key. A remote file cannot be re-measured
    // cheaply, so its size is bumped by one; the real size arrives with the next browse refresh.
    private suspend fun refreshedSize(file: MediaFile): Long = when {
        REMOTE_SCHEMES.any { file.path.startsWith(it) } -> file.size + 1
        file.path.startsWith("content://") || file.path.startsWith("file://") -> file.size
        else -> withContext(ioDispatcher) {
            val local = File(file.path)
            if (local.exists()) local.length() else file.size
        }
    }

    /** [newName] is for a document URI, whose tail is an encoded id rather than the file name. */
    fun updateRenamedFilePath(oldPath: String, newPath: String, newName: String? = null): Boolean {
        val updatedFiles = stateFlow.value.files.toMutableList()
        val fileIndex = updatedFiles.indexOfFirst { it.path == oldPath }
        if (fileIndex == -1) {
            Timber.w("updateRenamedFilePath: file not found by path '$oldPath'")
            return false
        }
        updatedFiles[fileIndex] = updatedFiles[fileIndex].copy(path = newPath, name = newName ?: File(newPath).name)
        updateState { it.copy(files = updatedFiles) }
        saveResumeState()
        Timber.d("File renamed in list at index=$fileIndex: '$oldPath' -> '$newPath'")
        return true
    }

    /**
     * Identifies the target by path, not by currentIndex, so it is safe to call after optimistic
     * navigation has already advanced currentIndex.
     * @return true if files remain, false if the list is now empty
     */
    fun removeFileFromList(filePath: String, operation: String): Boolean {
        val currentState = stateFlow.value
        val updatedFiles = currentState.files.toMutableList()
        val removeIndex = updatedFiles.indexOfFirst { it.path == filePath }
        if (removeIndex == -1) {
            Timber.w("removeFileFromList: '$filePath' not found in list (already removed?)")
            return updatedFiles.isNotEmpty()
        }
        updatedFiles.removeAt(removeIndex)
        if (updatedFiles.isNotEmpty()) {
            val currentIndex = currentState.currentIndex
            val newIndex = when {
                currentIndex > removeIndex -> (currentIndex - 1).coerceAtLeast(0)
                currentIndex >= updatedFiles.size -> 0
                else -> currentIndex
            }
            updateState { it.copy(files = updatedFiles, currentIndex = newIndex) }
            saveResumeState()
            Timber.d("File $operation removed at index=$removeIndex, size=${updatedFiles.size}, current=$newIndex")
        }
        return updatedFiles.isNotEmpty()
    }

    fun toggleFavorite() {
        val currentFile = stateFlow.value.currentFile ?: return
        val resource = stateFlow.value.resource ?: return
        flipFavorite(currentFile.path)
        scope.launch {
            // A Favorites entry points at its original resource; that one owns the favorite row.
            runCatching { favoritesUseCase.toggleFavorite(currentFile, currentFile.resourceId ?: resource.id) }
                .onFailure { e ->
                    e.errorUnlessCancellation("Error toggling favorite")
                    flipFavorite(currentFile.path)
                    sendEvent(PlayerEvent.ShowError(context.getString(R.string.error_favorite_status_update_failed)))
                }
        }
    }

    private fun flipFavorite(path: String) {
        val updatedFiles = stateFlow.value.files.map {
            if (it.path == path) it.copy(isFavorite = !it.isFavorite) else it
        }
        updateState { it.copy(files = updatedFiles) }
    }

    private companion object {
        val REMOTE_SCHEMES = listOf("smb://", "sftp://", "ftp://", "cloud://")
    }
}
