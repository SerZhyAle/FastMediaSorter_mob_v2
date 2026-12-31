package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.os.Build
import android.os.Environment
import com.google.gson.GsonBuilder
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.db.FavoritesDao
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.domain.model.ExportedFavorite
import com.sza.fastmediasorter.domain.model.FavoritesExportFile
import com.sza.fastmediasorter.domain.model.FavoritesExportResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject

class ExportFavoritesUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val favoritesDao: FavoritesDao,
    private val resourceDao: ResourceDao,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {

    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val fileDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss")
    private val isoFormatter = DateTimeFormatter.ISO_INSTANT

    /**
     * S1565: the export content without a destination, so a transfer can hand the same bytes to a
     * device file or to Google Drive. [invoke] keeps writing to Downloads exactly as before.
     */
    suspend fun buildExportFile(): FavoritesExportFile {
        val favorites = favoritesDao.getFileFavoritesSync()
        val resourceIds = favorites.map { it.resourceId }.toSet()
        val resourceMap = resourceIds.mapNotNull { id ->
            resourceDao.getResourceByIdSync(id)?.let { id to it }
        }.toMap()
        val exported = favorites.map { entity ->
            val resource = resourceMap[entity.resourceId]
            ExportedFavorite(
                uri = entity.uri,
                resourceId = entity.resourceId,
                resourceName = resource?.name ?: "",
                resourcePath = resource?.path ?: "",
                displayName = entity.displayName,
                mediaType = entity.mediaType,
                size = entity.size,
                dateModified = entity.dateModified,
                addedTimestamp = entity.addedTimestamp
            )
        }
        return FavoritesExportFile(
            exportDate = isoFormatter.format(Instant.now()),
            appVersion = BuildConfig.VERSION_NAME,
            deviceName = Build.MODEL,
            totalCount = exported.size,
            favorites = exported
        )
    }

    /** S1565: the same content serialized, for a transfer that carries bytes rather than a path. */
    suspend fun exportToJson(): String =
        gson.toJson(buildExportFile(), FavoritesExportFile::class.java)

    suspend operator fun invoke(): FavoritesExportResult {
        return try {
            // S0783: export file favorites only; live-channel favorites are not part of the favorites
            // export/import contract (they live in the streams catalog).
            val favorites = favoritesDao.getFileFavoritesSync()
            if (favorites.isEmpty()) {
                return writeToFile(
                    FavoritesExportFile(
                        exportDate = isoFormatter.format(Instant.now()),
                        appVersion = BuildConfig.VERSION_NAME,
                        deviceName = Build.MODEL,
                        totalCount = 0,
                        favorites = emptyList()
                    )
                )
            }

            // Build resource lookup map (id → entity)
            val resourceIds = favorites.map { it.resourceId }.toSet()
            val resourceMap = resourceIds.mapNotNull { id ->
                resourceDao.getResourceByIdSync(id)?.let { id to it }
            }.toMap()

            val exportedFavorites = favorites.map { entity ->
                val resource = resourceMap[entity.resourceId]
                ExportedFavorite(
                    uri = entity.uri,
                    resourceId = entity.resourceId,
                    resourceName = resource?.name ?: "",
                    resourcePath = resource?.path ?: "",
                    displayName = entity.displayName,
                    mediaType = entity.mediaType,
                    size = entity.size,
                    dateModified = entity.dateModified,
                    addedTimestamp = entity.addedTimestamp
                )
            }

            writeToFile(
                FavoritesExportFile(
                    exportDate = isoFormatter.format(Instant.now()),
                    appVersion = BuildConfig.VERSION_NAME,
                    deviceName = Build.MODEL,
                    totalCount = exportedFavorites.size,
                    favorites = exportedFavorites
                )
            )
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Export favorites failed")
            FavoritesExportResult(
                filePath = "",
                totalExported = 0,
                fileSizeBytes = 0,
                isSuccess = false,
                errorMessage = e.message
            )
        }
    }

    // Callers launch from viewModelScope, so serialising and writing to Downloads must leave Main here.
    private suspend fun writeToFile(exportFile: FavoritesExportFile): FavoritesExportResult =
        withContext(ioDispatcher) { writeToDownloads(exportFile) }

    private fun writeToDownloads(exportFile: FavoritesExportFile): FavoritesExportResult {
        // The name is read by a person, so it follows their clock; the content stays UTC. Nothing parses it.
        val timestamp = fileDateFormatter.withZone(ZoneId.systemDefault()).format(Instant.now())
        val fileName = "favorites_export_$timestamp.json"
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val outputFile = File(downloadsDir, fileName)

        val json = gson.toJson(exportFile)
        outputFile.writeText(json, Charsets.UTF_8)

        Timber.d("Favorites exported to ${outputFile.absolutePath}, count=${exportFile.totalCount}")
        return FavoritesExportResult(
            filePath = outputFile.absolutePath,
            totalExported = exportFile.totalCount,
            fileSizeBytes = outputFile.length(),
            isSuccess = true
        )
    }
}
