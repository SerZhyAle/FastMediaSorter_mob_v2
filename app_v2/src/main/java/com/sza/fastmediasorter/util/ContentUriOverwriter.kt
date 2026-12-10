package com.sza.fastmediasorter.util

import android.content.ContentResolver
import android.net.Uri
import com.sza.fastmediasorter.data.transfer.openSyncedOutputStream
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * S5124: overwrites a content URI the app cannot swap by rename. The old bytes are staged in a private
 * directory first and written back when the new write fails, so a half-written stream never becomes the
 * only copy. The staged copy survives only when the restore fails too.
 */
object ContentUriOverwriter {

    private const val TRUNCATE_MODE = "wt"

    /** @throws IOException when the old bytes cannot be read or the new ones cannot be written. */
    fun overwrite(resolver: ContentResolver, uri: Uri, bytes: ByteArray, backupDir: File) {
        backupDir.mkdirs()
        val backup = File.createTempFile("fms_uri_", ".bak", backupDir)
        var keepBackup = false
        try {
            copyOut(resolver, uri, backup)
            var written = false
            try {
                writeBytes(resolver, uri, bytes)
                written = true
            } finally {
                if (!written) {
                    // Set first: a restore that throws past its own handling must still leave the copy.
                    keepBackup = true
                    keepBackup = !restore(resolver, uri, backup)
                }
            }
        } finally {
            if (!keepBackup && !backup.delete()) Timber.w("Failed to delete the URI backup %s", backup.path)
        }
    }

    private fun copyOut(resolver: ContentResolver, uri: Uri, backup: File) {
        val input = resolver.openInputStream(uri) ?: throw IOException("Cannot read $uri before overwriting it")
        input.use { source -> backup.outputStream().use { source.copyTo(it) } }
    }

    private fun writeBytes(resolver: ContentResolver, uri: Uri, bytes: ByteArray) {
        // Synced: the staged copy is dropped on success, so a close that only reached the cache is not enough.
        val output = resolver.openSyncedOutputStream(uri, TRUNCATE_MODE) ?: throw IOException("Cannot write $uri")
        output.use { it.write(bytes) }
    }

    private fun restore(resolver: ContentResolver, uri: Uri, backup: File): Boolean = try {
        writeBytes(resolver, uri, backup.readBytes())
        true
    } catch (e: IOException) {
        Timber.e(e, "Restore of %s failed, the old bytes are kept at %s", uri, backup.path)
        false
    } catch (e: SecurityException) {
        Timber.e(e, "Restore of %s was refused, the old bytes are kept at %s", uri, backup.path)
        false
    }
}
