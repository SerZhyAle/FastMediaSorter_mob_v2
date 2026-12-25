package com.sza.fastmediasorter.util.image

import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.sza.fastmediasorter.core.storage.openSyncedOutputStream
import com.sza.fastmediasorter.core.util.PathUtils
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * Resolves MediaStore write-consent URIs for shared-storage images on Android 11+ (API 30+)
 * where direct `File` writes fail without `MANAGE_EXTERNAL_STORAGE`.
 */
object MediaStoreWriteConsent {

    private const val WRITE_MODE = "w"

    fun isMediaStoreUri(uri: Uri): Boolean =
        uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority == MediaStore.AUTHORITY

    fun isSharedStorageImagePath(context: Context, path: String): Boolean {
        val localPath = path.removePrefix("file://")
        val isCandidate = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            localPath.startsWith("/") &&
            !localPath.contains("/Android/data/") &&
            !localPath.contains("/Android/obb/")
        if (!isCandidate) return false
        val absolutePath = File(localPath).absolutePath
        val appOwnedRoots = listOfNotNull(
            context.filesDir?.absolutePath,
            context.cacheDir?.absolutePath,
            context.getExternalFilesDir(null)?.absolutePath,
            context.externalCacheDir?.absolutePath,
        )
        return appOwnedRoots.none { root -> absolutePath == root || absolutePath.startsWith("$root/") }
    }

    fun findImageUri(context: Context, path: String): Uri? = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> null
        path.startsWith("content://") -> Uri.parse(path).takeIf(::isMediaStoreUri)
        else -> {
            val localPath = path.removePrefix("file://")
            if (isSharedStorageImagePath(context, localPath)) {
                queryMediaStoreImageUri(context, File(localPath).absolutePath)
            } else {
                null
            }
        }
    }

    private fun queryMediaStoreImageUri(context: Context, absolutePath: String): Uri? {
        @Suppress("DEPRECATION")
        val selection = "${MediaStore.MediaColumns.DATA} = ?"
        return try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                arrayOf(absolutePath),
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            }
        } catch (e: SecurityException) {
            Timber.w(e, "MediaStoreWriteConsent: query refused for %s", absolutePath)
            null
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "MediaStoreWriteConsent: invalid query for %s", absolutePath)
            null
        } catch (e: IllegalStateException) {
            Timber.w(e, "MediaStoreWriteConsent: query failed for %s", absolutePath)
            null
        }
    }

    fun findConsentUriIfNeeded(context: Context, path: String): Uri? {
        val localPath = path.removePrefix("file://")
        val file = File(localPath)
        val needsConsent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            "://" !in localPath &&
            !PathUtils.isNetworkPath(localPath) &&
            file.exists() &&
            !file.canWrite()
        return if (needsConsent) findImageUri(context, localPath) else null
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun createWriteRequest(resolver: ContentResolver, uri: Uri): PendingIntent =
        MediaStore.createWriteRequest(resolver, listOf(uri))

    fun insertImageCopyIntoPictures(
        resolver: ContentResolver,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): String? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        var written = false
        try {
            val output = resolver.openSyncedOutputStream(uri, WRITE_MODE)
                ?: throw IOException("Cannot open output stream for $uri")
            output.use { it.write(bytes) }
            written = true
        } finally {
            if (!written) {
                resolver.delete(uri, null, null)
            }
        }
        return queryDisplayPath(resolver, uri) ?: uri.toString()
    }

    private fun queryDisplayPath(resolver: ContentResolver, uri: Uri): String? {
        @Suppress("DEPRECATION")
        val dataColumn = MediaStore.MediaColumns.DATA
        return try {
            resolver.query(uri, arrayOf(dataColumn), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(dataColumn)
                if (index < 0) null else cursor.getString(index)?.takeIf { it.isNotBlank() }
            }
        } catch (e: SecurityException) {
            Timber.w(e, "MediaStoreWriteConsent: path lookup refused for %s", uri)
            null
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "MediaStoreWriteConsent: invalid path lookup for %s", uri)
            null
        }
    }
}
