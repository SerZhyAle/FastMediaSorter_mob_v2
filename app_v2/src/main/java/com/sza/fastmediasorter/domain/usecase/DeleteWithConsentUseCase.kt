package com.sza.fastmediasorter.domain.usecase

import android.app.PendingIntent
import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * Deletes a batch that may hold files another app wrote: Android is asked for them together, and only the
 * paths that are really gone are reported.
 */
class DeleteWithConsentUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val deleteFilesUseCase: DeleteFilesUseCase,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    /**
     * Returns the paths confirmed as gone. A "no" from [askConsent] leaves every file that needed it in place.
     * [toTrash] null follows the user's setting. [onSystemTrash] says that files went into Android's trash.
     */
    suspend operator fun invoke(
        files: List<File>,
        toTrash: Boolean? = null,
        onSystemTrash: () -> Unit = {},
        askConsent: suspend (PendingIntent) -> Boolean,
    ): Set<String> = withContext(ioDispatcher) {
        // Local files go first, so that a "no" arrives before anything else has been deleted.
        val (local, other) = files.partition { it.path.startsWith(LOCAL_PREFIX) }
        val onDisk = local.filter { it.exists() }
        var refused = false
        val result = if (local.isEmpty()) {
            nothingDone()
        } else {
            runWithConsent(
                FileOperation.Delete(local),
                { request -> askConsent(request).also { granted -> refused = refused || !granted } },
            ) { operation -> delete((operation as FileOperation.Delete).files, toTrash) }
        }
        val confirmed = result.confirmedPaths(local) + onDisk.filterNot { it.exists() }.map { it.absolutePath }
        if (result.filesInSystemTrash.isNotEmpty()) onSystemTrash()
        if (refused) confirmed else confirmed + delete(other, toTrash).confirmedPaths(other)
    }

    /** True when Android puts its own question about [files], so the app's question would be a second one. */
    suspend fun isAskedBySystem(files: List<File>): Boolean = withContext(ioDispatcher) {
        MediaStoreWriteConsent.findForeignMediaUris(context, files.map { it.path }).isNotEmpty()
    }

    private suspend fun delete(files: List<File>, toTrash: Boolean?): FileOperationResult =
        if (files.isEmpty()) nothingDone() else deleteFilesUseCase(files, toTrash)

    private fun nothingDone() = FileOperationResult.Success(0, FileOperation.Delete(emptyList()))

    // A Success covers every requested file unless the aggregating handler reports fewer, in which case only
    // its copied paths count. A Failure, a re-auth or an open question confirms nothing.
    private fun FileOperationResult.confirmedPaths(requested: List<File>): Set<String> = when (this) {
        is FileOperationResult.Success ->
            if (processedCount >= requested.size) {
                requested.mapTo(mutableSetOf()) { it.absolutePath }
            } else {
                copiedFilePaths.toSet()
            }
        is FileOperationResult.PartialSuccess -> deletedPaths.toSet()
        else -> emptySet()
    }

    private companion object {
        const val LOCAL_PREFIX = "/"
    }
}
