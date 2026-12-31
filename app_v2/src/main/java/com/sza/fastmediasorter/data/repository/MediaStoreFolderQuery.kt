package com.sza.fastmediasorter.data.repository

import android.content.ContentResolver
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.sza.fastmediasorter.domain.model.MediaType
import timber.log.Timber
import java.io.File

/**
 * S3960: the folder-scoped MediaStore selection and the count-only walk of a folder's direct children.
 *
 * Lives beside [MediaStoreRepositoryImpl] rather than inside it because that class already sits at
 * detekt's LargeClass ceiling.
 */
internal fun mediaStoreFolderPathArg(folderPath: String): String =
    if (folderPath.endsWith("/")) folderPath else "$folderPath/"

/**
 * MediaStore.Files indexes directories alongside regular files (MEDIA_TYPE_NONE, MIME_TYPE null or
 * directory MIME). Exclude them so All Files mode never classifies a folder as MediaType.TEXT.
 */
internal fun isMediaStoreDirectoryRow(path: String, mime: String?): Boolean =
    mime.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true) || File(path).isDirectory

/**
 * The DATA selection for rows under [pathArg]. A non-recursive listing also excludes `<folder>/%/%`, so
 * the provider returns direct children only instead of every descendant of DCIM or Download for the
 * caller to drop in memory.
 */
internal fun mediaStoreFolderSelection(pathArg: String, recursive: Boolean): Pair<String, Array<String>> {
    // Escape SQLite LIKE wildcards (% and _) in the path to prevent matching unrelated files
    val escaped = pathArg.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    val like = "${MediaStore.Files.FileColumns.DATA} LIKE ? ESCAPE '\\'"
    return if (recursive) {
        like to arrayOf("$escaped%")
    } else {
        "$like AND ${MediaStore.Files.FileColumns.DATA} NOT LIKE ? ESCAPE '\\'" to
            arrayOf("$escaped%", "$escaped%/%")
    }
}

/**
 * Row count and media types of the visible direct children of [folderPath], filtered as a non-recursive
 * listing with hidden files off filters them, without building a MediaFile per row.
 */
internal fun countMediaStoreDirectChildren(
    resolver: ContentResolver,
    folderPath: String,
    allowedTypes: Set<MediaType>,
    isTrashPath: (String) -> Boolean,
    resolveType: (String, String?, Int) -> MediaType?,
): Pair<Int, Set<MediaType>> {
    val pathArg = mediaStoreFolderPathArg(folderPath)
    val (selection, selectionArgs) = mediaStoreFolderSelection(pathArg, recursive = false)
    val projection = arrayOf(
        MediaStore.Files.FileColumns.DATA,
        MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.MIME_TYPE,
        MediaStore.Files.FileColumns.MEDIA_TYPE,
    )
    var count = 0
    val types = mutableSetOf<MediaType>()
    val uri = MediaStore.Files.getContentUri("external")
    resolver.query(uri, projection, selection, selectionArgs, null)?.use { cursor ->
        val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
        val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
        val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
        val typeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
        while (cursor.moveToNext()) {
            val path = cursor.getString(dataCol).orEmpty()
            if (!isVisibleDirectChild(path, pathArg, isTrashPath)) continue
            val mime = cursor.getString(mimeCol)
            if (!isMediaStoreDirectoryRow(path, mime)) {
                val name = cursor.getString(nameCol) ?: File(path).name
                val type = resolveType(name, mime, cursor.getInt(typeCol))
                if (type != null && type in allowedTypes) {
                    count++
                    types += type
                }
            }
        }
    }
    return count to types
}

private fun isVisibleDirectChild(path: String, pathArg: String, isTrashPath: (String) -> Boolean): Boolean {
    if (path.isEmpty() || isTrashPath(path)) return false
    val relative = path.removePrefix(pathArg)
    return !relative.contains('/') && !relative.startsWith(".")
}

internal fun findCameraFolderPathInternal(resolver: ContentResolver): String {
    val fallbackPath = "/storage/emulated/0/DCIM/Camera"
    val uri = MediaStore.Images.Media.getContentUri("external")
    val projection = arrayOf(MediaStore.Images.Media.DATA)
    val selection = "${MediaStore.Images.Media.BUCKET_DISPLAY_NAME} = ?"
    val selectionArgs = arrayOf("Camera")

    try {
        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val queryArgs = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                putStringArray(
                    ContentResolver.QUERY_ARG_SORT_COLUMNS,
                    arrayOf(MediaStore.Images.Media.DATE_MODIFIED)
                )
                putInt(
                    ContentResolver.QUERY_ARG_SORT_DIRECTION,
                    ContentResolver.QUERY_SORT_DIRECTION_DESCENDING
                )
                putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
            }
            resolver.query(uri, projection, queryArgs, null)
        } else {
            resolver.query(
                uri,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC LIMIT 1"
            )
        }

        cursor?.use { c ->
            if (c.moveToFirst()) {
                val dataCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)
                val filePath = c.getString(dataCol)
                val parentFolder = filePath?.takeIf { it.isNotEmpty() }?.let { File(it).parent }
                if (!parentFolder.isNullOrEmpty()) {
                    Timber.d("MediaStoreRepository: Found camera folder via MediaStore: $parentFolder")
                    return parentFolder
                }
            }
        }
    } catch (e: SecurityException) {
        Timber.e(e, "Permission denied finding Camera folder path in MediaStore")
    } catch (e: IllegalArgumentException) {
        Timber.e(e, "Error querying Camera folder path in MediaStore")
    }

    Timber.d("MediaStoreRepository: Camera folder not found in MediaStore. Using fallback: $fallbackPath")
    return fallbackPath
}

internal fun resolveMediaStoreRowType(
    name: String,
    mime: String?,
    mediaTypeInt: Int,
    isAllFilesMode: Boolean = false
): MediaType? = when {
    mime.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true) -> null
    mediaTypeInt == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE && name.endsWith(".gif", ignoreCase = true) ->
        MediaType.GIF
    mediaTypeInt == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaType.IMAGE
    mediaTypeInt == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaType.VIDEO
    mediaTypeInt == MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> {
        val ext = name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        if (ext in com.sza.fastmediasorter.data.common.MediaTypeUtils.AUDIO_EXTENSIONS) {
            MediaType.AUDIO
        } else {
            MediaType.BINARY_OTHER
        }
    }
    else -> com.sza.fastmediasorter.data.common.MediaTypeUtils.getMediaType(name)
        ?: com.sza.fastmediasorter.data.common.MediaTypeUtils.getMediaTypeFromMime(mime)
        ?: com.sza.fastmediasorter.data.common.MediaTypeUtils.getMediaTypeForAllFiles(name, isAllFilesMode)
}
