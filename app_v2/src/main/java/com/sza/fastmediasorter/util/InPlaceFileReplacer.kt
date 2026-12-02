package com.sza.fastmediasorter.util

import android.graphics.Bitmap
import android.system.ErrnoException
import android.system.OsConstants
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Replaces a file that may be the user's only copy of a photo or GIF without ever truncating it: the
 * new content is written into a hidden sibling file and swapped in by rename, so a failed encode, a
 * full disk, an out-of-memory error or a kill mid-write leaves the original untouched.
 *
 * When MediaProvider FUSE refuses sibling `.tmp` creation in media-restricted public collections
 * (`DCIM/`, `Pictures/`, `Movies/`) with `EPERM`/`EACCES`, the replacement is fully encoded and
 * synced in a private temporary staging file first and copied over [target] only after [write]
 * succeeds.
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
     * @throws IOException when the write or the swap fails; [target] then still holds its old bytes,
     *   except in the one case described on [swapIn].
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
        // Same directory so the rename stays on one filesystem; the leading dot keeps scanners off it.
        val tempFile = File(target.absoluteFile.parentFile, ".${target.name}.$tag.tmp")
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
            keepTempFile = !swapIn(tempFile, target)
            if (keepTempFile) throw IOException("Replacement of ${target.path} left at ${tempFile.path}")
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
        try {
            val written = FileOutputStream(stagedFile).use { out ->
                write(out).also { ok -> if (ok) out.fd.sync() }
            }
            if (!written) throw IOException("Failed to write the replacement of ${target.path}")
            overwriteInPlace(stagedFile, target)
        } finally {
            if (stagedFile.exists() && !stagedFile.delete()) {
                Timber.w("Failed to delete staged temporary file: ${stagedFile.path}")
            }
        }
    }

    private fun overwriteInPlace(stagedFile: File, target: File) {
        FileInputStream(stagedFile).use { input ->
            FileOutputStream(target).use { out ->
                input.copyTo(out)
                out.flush()
                out.fd.sync()
            }
        }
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

    /** Encodes [bitmap] into [target] in the format its extension names. */
    fun replaceWithBitmap(target: File, bitmap: Bitmap, tag: String) {
        val format = compressFormatFor(target)
        val quality = if (format == Bitmap.CompressFormat.PNG) PNG_QUALITY else LOSSY_QUALITY
        replace(target, tag) { out -> bitmap.compress(format, quality, out) }
    }

    /** Re-encodes as JPEG regardless of the extension, for callers whose source is always a JPEG. */
    fun replaceWithJpeg(target: File, bitmap: Bitmap, quality: Int, tag: String) {
        replace(target, tag) { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) }
    }

    private fun compressFormatFor(file: File): Bitmap.CompressFormat = when (file.extension.lowercase()) {
        "png" -> Bitmap.CompressFormat.PNG
        "webp" -> Bitmap.CompressFormat.WEBP
        else -> Bitmap.CompressFormat.JPEG
    }

    /**
     * Some filesystems refuse to rename over an existing file; there the original is deleted first.
     * @return false only when that fallback deleted the original and then failed, leaving [source]
     *   as the one full copy that must not be cleaned up.
     */
    private fun swapIn(source: File, target: File): Boolean {
        if (source.renameTo(target)) return true
        if (target.exists() && !target.delete()) throw IOException("Failed to replace ${target.path}")
        return source.renameTo(target)
    }
}
