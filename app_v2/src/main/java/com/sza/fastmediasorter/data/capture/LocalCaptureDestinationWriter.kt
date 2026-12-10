package com.sza.fastmediasorter.data.capture

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.sza.fastmediasorter.data.transfer.FileExistsException
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationClassifier
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.openSyncedOutputStream
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.utils.SafHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Writes a finished capture into an on-device folder - a plain path through the MediaStore-aware
 * writer, or a SAF tree. The final name is chosen here against the destination's own listing
 * (CAPTURE-OUTPUT rules 5 and 6), so an existing file is never replaced and the storage layer never
 * appends a suffix of its own.
 */
@Singleton
class LocalCaptureDestinationWriter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val destinationClassifier: LocalDestinationClassifier,
    private val destinationWriter: LocalDestinationWriter,
) {

    /** [location] is the committed path or URI; [displayName] is the name the file really got. */
    data class Saved(val location: String, val displayName: String)

    // Absolute paths and normalized SAF tree/name keys a capture of this process has chosen and not
    // finished writing. The destination listing cannot show a name another capture chose but has not
    // created yet, so two same-second captures of one kind would otherwise both take it.
    private val reservedPaths = HashSet<String>()

    suspend fun write(tempFile: File, destinationPath: String, displayName: String): Result<String> =
        writeCapture(tempFile, destinationPath, displayName).map { it.location }

    suspend fun writeCapture(tempFile: File, destinationPath: String, displayName: String): Result<Saved> =
        withContext(Dispatchers.IO) {
            if (isSafDestination(destinationPath)) {
                writeToSafTree(tempFile, destinationPath, displayName)
            } else {
                writeToFilePath(tempFile, destinationPath, displayName)
            }
        }

    internal fun isSafDestination(destinationPath: String): Boolean =
        destinationPath.startsWith("content:/")

    internal fun normalizeSafDestination(destinationPath: String): String =
        SafHelper.normalizeContentUri(destinationPath)

    private fun writeToSafTree(
        tempFile: File,
        destinationPath: String,
        displayName: String,
    ): Result<Saved> = runCatching {
        val normalizedPath = normalizeSafDestination(destinationPath)
        val root = SafHelper.getTreeRoot(context, normalizedPath)
            ?: throw IOException("Cannot open SAF tree for capture")
        // findFile lists the whole tree per call; one listing serves every ordinal candidate.
        val takenNames = root.listFiles().mapNotNullTo(HashSet()) { it.name }
        val refused = HashSet<String>()
        var saved: Saved? = null
        while (saved == null && refused.size < MAX_NAME_ATTEMPTS) {
            val finalName = reserveFreeSafName(normalizedPath, displayName, takenNames, refused)
            val reservationKey = safReservationKey(normalizedPath, finalName)
            try {
                val document = createExclusiveSafDocument(root, finalName, takenNames)
                if (document != null) {
                    writeIntoSafDocument(tempFile, document)
                    saved = Saved(document.uri.toString(), finalName)
                } else {
                    refused += finalName
                }
            } finally {
                synchronized(reservedPaths) { reservedPaths -= reservationKey }
            }
        }
        saved ?: throw IOException("Cannot create unique capture document in SAF tree")
    }.onFailure { if (it is CancellationException) throw it }

    private fun reserveFreeSafName(
        normalizedTreeUri: String,
        displayName: String,
        takenNames: Set<String>,
        refused: Set<String>,
    ): String = synchronized(reservedPaths) {
        val finalName = CaptureFileNamer.nextFreeName(displayName) { name ->
            name in takenNames ||
                name in refused ||
                safReservationKey(normalizedTreeUri, name) in reservedPaths
        }
        reservedPaths += safReservationKey(normalizedTreeUri, finalName)
        finalName
    }

    private fun safReservationKey(normalizedTreeUri: String, displayName: String): String =
        "${normalizedTreeUri.trimEnd('/')}/$displayName"

    private fun createExclusiveSafDocument(
        root: DocumentFile,
        finalName: String,
        takenNames: MutableSet<String>,
    ): DocumentFile? {
        // Call createFile directly instead of SafHelper.getOrCreateWritableChildFile so an existing
        // sibling created after listFiles is never returned, truncated, or deleted on error.
        val created = root.createFile(SafHelper.guessMimeType(finalName), finalName)
        return when {
            created == null -> {
                // Distinguish a provider refusing a newly taken name from a hard write failure.
                val freshNames = root.listFiles().mapNotNullTo(HashSet()) { it.name }
                takenNames += freshNames
                if (freshNames.none { it.equals(finalName, ignoreCase = true) }) {
                    throw IOException("Cannot create capture document in SAF tree")
                }
                null
            }
            // ExternalStorageProvider auto-renames on collision (for example appending " (1)"),
            // breaking CAPTURE-OUTPUT rules 5-6; discard that empty document and retry the next ordinal.
            created.name != finalName -> {
                deletePartialDocument(created)
                null
            }
            else -> created
        }
    }

    private fun writeIntoSafDocument(tempFile: File, document: DocumentFile) {
        var copied = false
        try {
            copyIntoDocument(tempFile, document)
            copied = true
        } finally {
            if (!copied) deletePartialDocument(document)
        }
    }

    private fun copyIntoDocument(tempFile: File, document: DocumentFile) {
        tempFile.inputStream().use { input ->
            context.contentResolver.openSyncedOutputStream(document.uri, "w")?.use { output ->
                input.copyTo(output)
            } ?: throw IOException("Cannot open SAF destination output stream")
        }
    }

    // The document was created under the capture's final name before the copy; a failed copy must
    // not leave an empty or truncated file in the user's folder (the file-path branch aborts its sink).
    private fun deletePartialDocument(document: DocumentFile) {
        if (!document.delete()) Timber.w("Capture: could not delete partial SAF document %s", document.uri)
    }

    private suspend fun writeToFilePath(
        tempFile: File,
        destinationPath: String,
        displayName: String,
    ): Result<Saved> {
        val dir = File(destinationPath)
        // A name the storage layer refused stays refused for this capture, so the next try asks for the
        // next rule 5 ordinal instead of the same name again.
        val refused = HashSet<String>()
        var result: Result<Saved>
        do {
            val finalName = reserveFreeName(dir, displayName, refused)
            val path = File(dir, finalName).absolutePath
            result = try {
                writeUnder(tempFile, path, finalName)
            } finally {
                synchronized(reservedPaths) { reservedPaths -= path }
            }
            val collided = result.exceptionOrNull() is FileExistsException
            if (collided) refused += finalName
        } while (collided && refused.size < MAX_NAME_ATTEMPTS)
        return result
    }

    private fun reserveFreeName(dir: File, displayName: String, refused: Set<String>): String =
        synchronized(reservedPaths) {
            val finalName = CaptureFileNamer.nextFreeName(displayName) { name ->
                val candidate = File(dir, name)
                name in refused || candidate.absolutePath in reservedPaths || candidate.exists()
            }
            reservedPaths += File(dir, finalName).absolutePath
            finalName
        }

    private suspend fun writeUnder(tempFile: File, path: String, finalName: String): Result<Saved> {
        // overwrite = false: a name free in the listing can still be held by a file or a row this app
        // cannot see - another app's, or a pending row an interrupted write left - and replacing it would
        // delete that file. The storage layer refuses instead, and the caller moves to the next ordinal.
        val sink = destinationWriter.open(destinationClassifier.classifyNewFile(path), overwrite = false)
            .getOrElse { return Result.failure(it) }
        return try {
            tempFile.inputStream().use { input -> input.copyTo(sink.outputStream) }
            sink.commit().map { Saved(it, finalName) }
        } catch (e: CancellationException) {
            sink.abort()
            throw e
        } catch (e: IOException) {
            sink.abort()
            Result.failure(e)
        }
    }

    private companion object {
        // Bounds the retries when the storage layer refuses every name it is offered, so the caller's
        // Download fallback still runs.
        const val MAX_NAME_ATTEMPTS = 16
    }
}
