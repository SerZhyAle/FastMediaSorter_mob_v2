package com.sza.fastmediasorter.data.transfer.strategy

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

internal data class LocalSource(
    val inputStream: InputStream,
    val size: Long,
    val lastModifiedMs: Long = 0L,
)

internal class SftpLocalSourceReader(private val context: Context) {
    fun open(source: String): Result<LocalSource> = runCatching {
        val uri = parseAndFixContentUri(source)
        if (uri.scheme == "content") {
            val stream = context.contentResolver.openInputStream(uri)
                ?: error("Cannot open source content URI")
            val (size, lastModifiedMs) = contentMetadata(uri)
            LocalSource(stream, size, lastModifiedMs)
        } else {
            val file = File(uri.path ?: source)
            check(file.exists()) { "Source file not found" }
            LocalSource(FileInputStream(file), file.length(), file.lastModified())
        }
    }

    private fun parseAndFixContentUri(path: String): Uri =
        Uri.parse(
            if (path.startsWith("content:") && !path.startsWith("content://")) {
                path.replaceFirst(
                    "content:/",
                    "content://"
                )
            } else {
                path
            }
        )

    private fun contentMetadata(uri: Uri): Pair<Long, Long> = runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use 0L to 0L
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else 0L
            val docModIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val mediaModIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            val lastModifiedMs = when {
                docModIndex >= 0 && !cursor.isNull(docModIndex) -> cursor.getLong(docModIndex)
                mediaModIndex >= 0 && !cursor.isNull(mediaModIndex) -> cursor.getLong(mediaModIndex) * MILLIS_PER_SECOND
                else -> 0L
            }
            size to lastModifiedMs
        } ?: (0L to 0L)
    }.getOrDefault(0L to 0L)

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}
