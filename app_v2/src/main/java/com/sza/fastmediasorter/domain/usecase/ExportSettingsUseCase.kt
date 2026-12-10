package com.sza.fastmediasorter.domain.usecase

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.transfer.fillInsertedRow
import com.sza.fastmediasorter.data.transfer.writeSynced
import com.sza.fastmediasorter.domain.repository.RawSettingsRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/**
 * Exports settings to Downloads as the cross-product `sza-settings-backup` 1.0 UTF-8 JSON envelope
 * (SETTINGS-BACKUP 0.2, F141) with allowlisted `extensions.fms-a` and zero secrets.
 */
class ExportSettingsUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val rawSettingsRepository: RawSettingsRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {
    companion object {
        const val EXPORT_FILE_NAME = "FastMediaSorter_backup.json"
        private const val MIME_JSON = "application/json"
    }

    suspend operator fun invoke(): Result<String> {
        return try {
            val settings = settingsRepository.getSettings().first()
            val language = LocaleHelper.getLanguage(context)
            val ownExt = rawSettingsRepository.exportAll()
                .filter { SharedSettingsKeyRegistry.isAllowedInFmsAExtension(it.key) }
            val json = SharedSettingsBackupCodec.encode(
                settings = settings,
                language = language,
                ownExtensionPreferences = ownExt,
                appVersionName = BuildConfig.VERSION_NAME
            )
            // The caller is a fragment's lifecycleScope: the delete, insert, copy and IS_PENDING commit
            // below are binder and disk work that must not run on its frame.
            val exportPath = withContext(ioDispatcher) { writeToDownloads(json, EXPORT_FILE_NAME) }
            Timber.i("Settings exported to: %s", exportPath)
            Result.success(exportPath)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to export settings")
            Result.failure(e)
        }
    }

    /**
     * True when Downloads already holds the export file. A failed check answers true: the caller then asks before
     * replacing, so an unreadable collection can never lead to a silent delete.
     */
    suspend fun backupExists(): Boolean = withContext(ioDispatcher) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                    arrayOf(EXPORT_FILE_NAME),
                    null,
                )?.use { cursor -> cursor.count > 0 } ?: true
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                File(downloadsDir, EXPORT_FILE_NAME).exists()
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Existing settings backup check failed; the caller asks before replacing")
            true
        }
    }

    /**
     * Write content to Downloads using the appropriate API for the Android version.
     * MediaStore for Android 10+ (API 29+), direct file access below.
     * Returns the content URI (Android 10+) or file path (older).
     */
    private fun writeToDownloads(content: String, fileName: String): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val contentValues = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, MIME_JSON)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

            // Delete existing file with same name (overwrite).
            resolver.delete(
                collection,
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf(fileName)
            )

            val uri = resolver.insert(collection, contentValues)
                ?: throw IllegalStateException("Failed to create file in Downloads")

            resolver.fillInsertedRow(uri) { it.write(content.toByteArray(Charsets.UTF_8)) }

            contentValues.clear()
            contentValues.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, contentValues, null, null)

            Timber.i("Settings exported successfully to URI: %s", uri)
            uri.toString()
        } else {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val exportFile = File(downloadsDir, fileName)
            exportFile.writeSynced { it.write(content.toByteArray(Charsets.UTF_8)) }
            MediaStoreNotifier.notifyFile(context, exportFile.absolutePath, "settings-export")
            exportFile.absolutePath
        }
    }
}
