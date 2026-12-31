package com.sza.fastmediasorter.util.image

import android.Manifest
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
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
    private const val SHARED_STORAGE_PREFIX = "/storage/"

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
                queryMediaStoreUri(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, File(localPath).absolutePath)
            } else {
                null
            }
        }
    }

    /** The image, video or audio row of a shared-storage file; no other kind of file can be consented to. */
    @RequiresApi(Build.VERSION_CODES.R)
    fun findMediaUri(context: Context, path: String): Uri? =
        if (isSharedStorageImagePath(context, path)) {
            listOf(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            ).firstNotNullOfOrNull { queryMediaStoreUri(context, it, path) }
        } else {
            null
        }

    /**
     * The rows of [paths] a move to the trash cannot take along: another app wrote them, so Android has to be
     * asked, and a yes puts them into its own trash. Empty when the app may delete without asking.
     */
    fun findForeignMediaUris(context: Context, paths: List<String>): List<Uri> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || canDeleteWithoutAsking(context)) return emptyList()
        return paths.filterNot { File(it).canWrite() }.mapNotNull { findMediaUri(context, it) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun canDeleteWithoutAsking(context: Context): Boolean {
        val managesMedia = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.MANAGE_MEDIA) == PackageManager.PERMISSION_GRANTED
        return managesMedia || Environment.isExternalStorageManager()
    }

    /**
     * Whether a soft delete of [path] that this app's `.trash` cannot take goes to Android's own trash:
     * shared storage on API 30+ without All files access, where a `.trash` beside media cannot be written.
     */
    fun usesSystemTrash(path: String): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            path.startsWith(SHARED_STORAGE_PREFIX) &&
            !path.contains("/Android/data/") &&
            !path.contains("/Android/obb/") &&
            !Environment.isExternalStorageManager()

    /** Android's question about [uris]: into its trash for 30 days, or gone for good. */
    @RequiresApi(Build.VERSION_CODES.R)
    fun removalRequest(resolver: ContentResolver, uris: List<Uri>, toSystemTrash: Boolean): PendingIntent =
        if (toSystemTrash) {
            MediaStore.createTrashRequest(resolver, uris, true)
        } else {
            MediaStore.createDeleteRequest(resolver, uris)
        }

    /** Puts the app's own media file into Android's trash, which needs no question; false if it stays. */
    fun moveToSystemTrash(context: Context, path: String): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            findMediaUri(context, path)?.let { markTrashed(context.contentResolver, it) } == true

    @RequiresApi(Build.VERSION_CODES.R)
    private fun markTrashed(resolver: ContentResolver, uri: Uri): Boolean {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
        return try {
            resolver.update(uri, values, null, null) > 0
        } catch (e: SecurityException) {
            Timber.w(e, "MediaStoreWriteConsent: trashing refused for %s", uri)
            false
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "MediaStoreWriteConsent: invalid trashing of %s", uri)
            false
        } catch (e: IllegalStateException) {
            Timber.w(e, "MediaStoreWriteConsent: trashing failed for %s", uri)
            false
        }
    }

    fun isWriteGranted(context: Context, uri: Uri): Boolean = context.checkUriPermission(
        uri,
        Process.myPid(),
        Process.myUid(),
        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
    ) == PackageManager.PERMISSION_GRANTED

    private fun queryMediaStoreUri(context: Context, collection: Uri, absolutePath: String): Uri? {
        @Suppress("DEPRECATION")
        val selection = "${MediaStore.MediaColumns.DATA} = ?"
        return try {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                arrayOf(absolutePath),
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                ContentUris.withAppendedId(collection, id)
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
        return findPath(resolver, uri) ?: uri.toString()
    }

    /** The file a MediaStore row stands for now, which after an update may not be the name asked for. */
    fun findPath(resolver: ContentResolver, uri: Uri): String? {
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
