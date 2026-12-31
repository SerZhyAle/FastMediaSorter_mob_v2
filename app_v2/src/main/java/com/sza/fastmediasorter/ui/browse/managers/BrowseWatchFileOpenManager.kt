package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.transfer.WatchFilePath
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.ui.browse.BrowseEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Opens a file that lives on the paired watch: brings one copy to the phone's cache and shows that copy.
 *
 * The browse player is not used, because it reads by position and moves on to neighbouring files, and the
 * watch hands a file over only once and only from its beginning.
 */
class BrowseWatchFileOpenManager(
    private val context: Context,
    private val fileOperationUseCase: FileOperationUseCase,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val setLoading: (Boolean) -> Unit,
    private val sendEvent: (BrowseEvent) -> Unit
) {
    private var fetchJob: Job? = null

    /** Takes [file] over when it is on the watch and returns true; any other file is left to the caller. */
    fun openIfOnWatch(file: MediaFile): Boolean {
        val isOnWatch = WatchFilePath.isWatchFile(file.path)
        if (isOnWatch) {
            val previous = fetchJob
            fetchJob = scope.launch {
                // Joined, because the abandoned fetch still clears the loading state and its directory.
                previous?.cancelAndJoin()
                fetchAndShow(file)
            }
        }
        return isOnWatch
    }

    private suspend fun fetchAndShow(file: MediaFile) {
        setLoading(true)
        sendEvent(BrowseEvent.ShowMessage(context.getString(R.string.watch_files_opening)))
        try {
            val directory = File(context.cacheDir, OPENED_DIRECTORY)
            val result = withContext(ioDispatcher) {
                // Only the file being looked at is kept, so opening one after another does not fill the cache.
                directory.deleteRecursively()
                directory.mkdirs()
                fileOperationUseCase.execute(
                    FileOperation.Copy(sources = listOf(File(file.path)), destination = directory, overwrite = true)
                )
            }
            if (result is FileOperationResult.Success) {
                sendEvent(BrowseEvent.OpenLocalCopy(File(directory, file.name).path))
            } else {
                val reason = (result as? FileOperationResult.Failure)?.error
                sendEvent(BrowseEvent.ShowError(reason ?: context.getString(R.string.watch_files_failed)))
            }
        } finally {
            setLoading(false)
        }
    }

    private companion object {
        const val OPENED_DIRECTORY = "watch_opened"
    }
}
