package com.sza.fastmediasorter.domain.files

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.domain.usecase.ExportSettingsUseCase
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * S0406: finds the latest settings backup in Downloads - the unified JSON first, then the legacy XML.
 *
 * Each name is looked up in MediaStore, then read directly. The direct read covers backups not owned by the
 * current install (export -> uninstall -> reinstall, or a different package variant), which the MediaStore
 * Downloads query never returns under scoped storage.
 */
internal class SettingsBackupFileLocator(private val context: Context) {

    fun open(): InputStream? = open(ExportSettingsUseCase.EXPORT_FILE_NAME) ?: open(LEGACY_XML_FILE_NAME)

    private fun open(fileName: String): InputStream? {
        val owned = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) openFromMediaStore(fileName) else null
        return owned ?: openFromDownloads(fileName)
    }

    // LIKE rather than equality: Android names a second export "<base> (1).ext".
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun openFromMediaStore(fileName: String): InputStream? {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val id = context.contentResolver.query(
            collection,
            arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
            arrayOf("${fileName.substringBeforeLast(".")}%.${fileName.substringAfterLast(".")}"),
            "${MediaStore.Downloads.DATE_ADDED} DESC"
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
        return id?.let { found ->
            openOrNull { context.contentResolver.openInputStream(ContentUris.withAppendedId(collection, found)) }
        }
    }

    private fun openFromDownloads(fileName: String): InputStream? {
        // Without all-files access scoped storage blocks reading non-owned Downloads files.
        val readable = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            PermissionHelper.hasAllFilesAccessPermission(context)
        val match = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            .takeIf { readable }
            ?.listFiles { file -> isCopyOf(file, fileName) }
            ?.maxByOrNull { it.lastModified() }
        return match?.let { file -> openOrNull { file.inputStream() } }
    }

    private fun isCopyOf(file: File, fileName: String): Boolean =
        file.isFile &&
            file.name.startsWith(fileName.substringBeforeLast("."), ignoreCase = true) &&
            file.name.endsWith(".${fileName.substringAfterLast(".")}", ignoreCase = true)

    private fun openOrNull(source: () -> InputStream?): InputStream? = try {
        source()
    } catch (e: IOException) {
        Timber.e(e, "ImportSettings: a backup was found but could not be opened")
        null
    } catch (e: SecurityException) {
        Timber.e(e, "ImportSettings: a backup was found but may not be read")
        null
    }

    private companion object {
        const val LEGACY_XML_FILE_NAME = "FastMediaSorter_export.xml"
    }
}
