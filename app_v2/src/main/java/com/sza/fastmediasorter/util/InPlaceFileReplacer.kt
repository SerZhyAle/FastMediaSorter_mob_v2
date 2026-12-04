package com.sza.fastmediasorter.util

import android.graphics.Bitmap
import android.system.ErrnoException
import android.system.OsConstants
import com.sza.fastmediasorter.util.image.ImageMetadata
import com.sza.fastmediasorter.util.image.ImageMetadataWriter
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/** A swap that failed halfway and could not be undone; [survivors] hold the old and the new content. */
class ReplacementInterruptedException(val survivors: List<File>) :
    IOException("Replacement interrupted, content kept at ${survivors.joinToString { it.path }}")

/**
 * Replaces a file that may be the user's only copy of a photo or GIF without ever truncating it: the
 * new content is written into a sibling file and swapped in by rename, so a failed encode, a full disk,
 * an out-of-memory error or a kill mid-write leaves the original untouched. The sibling keeps the real
 * extension last (contract IMAGE-EDITOR rule 6), which also lets MediaProvider accept it.
 *
 * When MediaProvider FUSE refuses the sibling in media-restricted public collections (`DCIM/`,
 * `Pictures/`, `Movies/`) with `EPERM`/`EACCES`, the replacement is fully encoded and synced in a private
 * staging file first and copied over the target only after the write succeeds, with a private copy of
 * the old bytes kept until that copy is complete.
 *
 * `FileOutputStream(original)` truncates the original before the first byte of the encode exists, and
 * `delete()` followed by `renameTo()` loses it when the rename is refused - both shapes are banned for
 * a file the user already owns.
 */
object InPlaceFileReplacer {

    private const val PNG_QUALITY = 100
    private const val LOSSY_QUALITY = 95
    private const val MAX_CAUSE_DEPTH = 16

    /**
     * Writes [target] from [write], which returns false when its encoder reports a failure.
     * @param tag distinguishes concurrent editors in the temporary file name.
     * @throws ReplacementInterruptedException when the swap failed halfway and could not be undone.
     * @throws IOException when the write or the swap fails; [target] then still holds its old bytes.
     */
    fun replace(target: File, tag: String, write: (OutputStream) -> Boolean) {
        replaceInternal(
            target = target,
            tag = tag,
            openSibling = ::FileOutputStream,
            fallbackStageDir = null,
            write = write
        )
    }

    internal fun replaceInternal(
        target: File,
        tag: String,
        openSibling: (File) -> FileOutputStream,
        fallbackStageDir: File?,
        write: (OutputStream) -> Boolean
    ) {
        // Same directory so the rename stays on one filesystem.
        val tempFile = freeSibling(target, "fms-tmp-$tag")
        val siblingStream = openSiblingOrNull(tempFile, openSibling)
        if (siblingStream != null) {
            replaceViaSibling(tempFile, siblingStream, target, write)
        } else {
            replaceViaStagedCopy(target, tag, fallbackStageDir, write)
        }
    }

    private fun openSiblingOrNull(
        tempFile: File,
        openSibling: (File) -> FileOutputStream
    ): FileOutputStream? = try {
        openSibling(tempFile)
    } catch (e: IOException) {
        if (!isSiblingPermissionError(e)) throw e
        Timber.d(e, "Sibling temp file creation refused (%s); falling back to private staging", tempFile.path)
        null
    }

    private fun replaceViaSibling(
        tempFile: File,
        siblingStream: FileOutputStream,
        target: File,
        write: (OutputStream) -> Boolean
    ) {
        var keepTempFile = false
        try {
            val written = siblingStream.use { out ->
                write(out).also { ok -> if (ok) out.fd.sync() }
            }
            if (!written) throw IOException("Failed to write the replacement of ${target.path}")
            swapIn(tempFile, target)
        } catch (e: ReplacementInterruptedException) {
            keepTempFile = true
            throw e
        } finally {
            if (!keepTempFile && tempFile.exists() && !tempFile.delete()) {
                Timber.w("Failed to delete temporary file: ${tempFile.path}")
            }
        }
    }

    private fun replaceViaStagedCopy(
        target: File,
        tag: String,
        fallbackStageDir: File?,
        write: (OutputStream) -> Boolean
    ) {
        val stagedFile = File.createTempFile("fms_${tag}_", ".tmp", fallbackStageDir)
        var keepStagedFile = false
        try {
            val written = FileOutputStream(stagedFile).use { out ->
                write(out).also { ok -> if (ok) out.fd.sync() }
            }
            if (!written) throw IOException("Failed to write the replacement of ${target.path}")
            overwriteInPlace(stagedFile, target, fallbackStageDir)
        } catch (e: ReplacementInterruptedException) {
            keepStagedFile = true
            throw e
        } finally {
            if (!keepStagedFile && stagedFile.exists() && !stagedFile.delete()) {
                Timber.w("Failed to delete staged temporary file: ${stagedFile.path}")
            }
        }
    }

    private fun overwriteInPlace(stagedFile: File, target: File, backupDir: File?) {
        val backup = if (target.exists()) {
            File.createTempFile("fms_bak_", ".tmp", backupDir).also { target.copyTo(it, overwrite = true) }
        } else {
            null
        }
        try {
            copyOver(stagedFile, target)
        } catch (e: IOException) {
            if (backup != null) restoreOrReport(backup, stagedFile, target)
            throw e
        }
        backup?.let(::deleteOrWarn)
    }

    private fun restoreOrReport(backup: File, stagedFile: File, target: File) {
        try {
            copyOver(backup, target)
        } catch (e: IOException) {
            Timber.e(e, "Failed to restore %s", target.path)
            throw ReplacementInterruptedException(listOf(backup, stagedFile))
        }
        deleteOrWarn(backup)
    }

    private fun copyOver(source: File, target: File) {
        FileInputStream(source).use { input ->
            FileOutputStream(target).use { out ->
                input.copyTo(out)
                out.flush()
                out.fd.sync()
            }
        }
    }

    private fun deleteOrWarn(file: File) {
        if (file.exists() && !file.delete()) Timber.w("Failed to delete temporary file: ${file.path}")
    }

    /** A free name beside [target] with [marker] before the extension; a survivor is never reused. */
    private fun freeSibling(target: File, marker: String): File {
        val extension = target.extension.let { if (it.isEmpty()) "" else ".$it" }
        return generateSequence(1) { it + 1 }
            .map { if (it == 1) marker else "$marker-$it" }
            .map { File(target.absoluteFile.parentFile, "${target.nameWithoutExtension}.$it$extension") }
            .first { !it.exists() }
    }
    private fun isSiblingPermissionError(error: IOException): Boolean =
        generateSequence<Throwable>(error) { it.cause }
            .take(MAX_CAUSE_DEPTH)
            .any { cause ->
                val isErrnoPermission = cause is ErrnoException &&
                    (cause.errno == OsConstants.EPERM || cause.errno == OsConstants.EACCES)
                val message = cause.message
                val hasPermissionToken = message != null &&
                    (message.contains("EPERM") || message.contains("EACCES"))
                isErrnoPermission || hasPermissionToken
            }

    /** Encodes [bitmap] into [target] in the format its extension names, with [metadata] inside. */
    fun replaceWithBitmap(
        target: File,
        bitmap: Bitmap,
        tag: String,
        metadata: ImageMetadata = ImageMetadata.EMPTY,
    ) {
        val format = compressFormatFor(target)
        val quality = if (format == Bitmap.CompressFormat.PNG) PNG_QUALITY else LOSSY_QUALITY
        if (metadata.isEmpty) {
            replace(target, tag) { out -> bitmap.compress(format, quality, out) }
            return
        }
        val encoded = File.createTempFile("fms_${tag}_", ".enc")
        try {
            val written = encoded.outputStream().use { bitmap.compress(format, quality, it) }
            if (!written) throw IOException("Failed to encode the replacement of ${target.path}")
            replace(target, tag) { out ->
                encoded.inputStream().buffered().use {
                    ImageMetadataWriter.embed(it, out, metadata, bitmap.width, bitmap.height)
                }
                true
            }
        } finally {
            deleteOrWarn(encoded)
        }
    }

    /** Re-encodes as JPEG regardless of the extension, for callers whose source is always a JPEG. */
    fun replaceWithJpeg(target: File, bitmap: Bitmap, quality: Int, tag: String) {
        replace(target, tag) { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) }
    }

    private fun compressFormatFor(file: File): Bitmap.CompressFormat = when (file.extension.lowercase()) {
        "png" -> Bitmap.CompressFormat.PNG
        "webp" -> Bitmap.CompressFormat.WEBP
        "jpg", "jpeg" -> Bitmap.CompressFormat.JPEG
        else -> throw IOException("No encoder for ${file.name}")
    }

    /**
     * Some filesystems refuse to rename over an existing file; there the original steps aside under a
     * `.fms-bak` name and comes back when the second rename fails too.
     */
    private fun swapIn(source: File, target: File) {
        if (source.renameTo(target)) return
        val backup = if (target.exists()) freeSibling(target, "fms-bak") else null
        if (backup != null && !target.renameTo(backup)) throw IOException("Failed to replace ${target.path}")
        if (!source.renameTo(target)) {
            val restored = backup == null || backup.renameTo(target)
            throw if (restored) {
                IOException("Failed to replace ${target.path}")
            } else {
                ReplacementInterruptedException(listOfNotNull(backup, source))
            }
        }
        backup?.let(::deleteOrWarn)
    }
}
