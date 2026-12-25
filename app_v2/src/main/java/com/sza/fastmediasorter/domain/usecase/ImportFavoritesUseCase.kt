package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.db.AppDatabase
import com.sza.fastmediasorter.data.local.db.FavoritesDao
import com.sza.fastmediasorter.data.local.db.FavoritesEntity
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.domain.model.ExportedFavorite
import com.sza.fastmediasorter.domain.model.FavoritesConflictStrategy
import com.sza.fastmediasorter.domain.model.FavoritesExportFile
import com.sza.fastmediasorter.domain.model.FavoritesImportDetail
import com.sza.fastmediasorter.domain.model.FavoritesImportPreview
import com.sza.fastmediasorter.domain.model.FavoritesImportResult
import com.sza.fastmediasorter.domain.model.FavoritesImportStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

private const val MAX_FILE_SIZE_BYTES = 10 * 1024 * 1024L // 10 MB
private const val SUPPORTED_MAJOR_VERSION = "1"
private const val SQLITE_IN_CLAUSE_LIMIT = 900
private const val PREVIEW_NAME_LIMIT = 5

class ImportFavoritesUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: AppDatabase,
    private val favoritesDao: FavoritesDao,
    private val resourceDao: ResourceDao,
    // The caller is viewModelScope on Main; the file read and the Gson parse must not run there.
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {

    private val gson = Gson()

    /** Parse and validate the file; return a preview without importing anything. */
    suspend fun preview(uri: Uri): Result<FavoritesImportPreview> {
        return try {
            val model = withContext(ioDispatcher) { readAndParse(uri) }.getOrThrow()
            val existingUris = findExistingUris(model.favorites)
            val alreadyExisting = existingUris.size
            val willBeAdded = model.favorites.size - alreadyExisting
            Result.success(
                FavoritesImportPreview(
                    sourceDevice = model.deviceName,
                    exportDate = model.exportDate,
                    totalInFile = model.totalCount,
                    alreadyExisting = alreadyExisting,
                    willBeAdded = willBeAdded.coerceAtLeast(0),
                    sampleNames = model.favorites.take(PREVIEW_NAME_LIMIT).map { it.displayName }
                )
            )
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Favorites import preview failed")
            Result.failure(e)
        }
    }

    /** Execute the import with the chosen conflict strategy. */
    suspend operator fun invoke(
        uri: Uri,
        strategy: FavoritesConflictStrategy
    ): FavoritesImportResult {
        return try {
            val model = withContext(ioDispatcher) { readAndParse(uri) }.getOrThrow()

            // Build resource path → id lookup
            val allResources = resourceDao.getAllResourcesSync()
            val resourcesByPath = allResources.associateBy { it.path }

            val existingUris = findExistingUris(model.favorites).toSet()

            val details = mutableListOf<FavoritesImportDetail>()
            var imported = 0
            var skipped = 0
            var failed = 0
            var unresolved = 0

            // One transaction: a kill mid-import must not leave a partially imported favorites set.
            // Per-row try/catch stays (best-effort reporting); FavoritesDao.insert is REPLACE, so
            // normal duplicates never throw and cannot poison the transaction.
            db.withTransaction {
                for (exported in model.favorites) {
                    val isDuplicate = exported.uri in existingUris

                    // Resolve local resource id via path match
                    val localResource = resourcesByPath[exported.resourcePath]

                    when {
                        localResource == null -> {
                            unresolved++
                            details += FavoritesImportDetail(
                                status = FavoritesImportStatus.UNRESOLVED,
                                displayName = exported.displayName,
                                resourceName = exported.resourceName,
                                reason = "Resource not found on this device"
                            )
                        }

                        isDuplicate && strategy == FavoritesConflictStrategy.SKIP -> {
                            skipped++
                            details += FavoritesImportDetail(
                                status = FavoritesImportStatus.SKIPPED,
                                displayName = exported.displayName,
                                resourceName = exported.resourceName,
                                reason = "Already in favorites"
                            )
                        }

                        else -> {
                            try {
                                val entity = exported.toEntity(localResource.id)
                                favoritesDao.insert(entity)
                                imported++
                                details += FavoritesImportDetail(
                                    status = FavoritesImportStatus.ADDED,
                                    displayName = exported.displayName,
                                    resourceName = exported.resourceName
                                )
                            } catch (e: Exception) {
                                e.rethrowIfCancellation()
                                failed++
                                Timber.e(e, "Failed to insert favorite: ${exported.displayName}")
                                details += FavoritesImportDetail(
                                    status = FavoritesImportStatus.FAILED,
                                    displayName = exported.displayName,
                                    resourceName = exported.resourceName,
                                    reason = e.message
                                )
                            }
                        }
                    }
                }
            }

            Timber.d("Favorites import complete: imported=$imported skipped=$skipped failed=$failed unresolved=$unresolved")
            FavoritesImportResult(
                imported = imported,
                skipped = skipped,
                failed = failed,
                unresolved = unresolved,
                details = details,
                isSuccess = true
            )
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Favorites import failed")
            FavoritesImportResult(
                imported = 0,
                skipped = 0,
                failed = 0,
                unresolved = 0,
                details = emptyList(),
                isSuccess = false,
                errorMessage = e.message
            )
        }
    }

    // Older framework SQLite caps bound variables at 999, so a backup past that size would fail the
    // whole preview/import with "too many SQL variables" if the uris went into one IN (..) query.
    private suspend fun findExistingUris(favorites: List<ExportedFavorite>): List<String> =
        favorites.map { it.uri }
            .distinct()
            .chunked(SQLITE_IN_CLAUSE_LIMIT)
            .flatMap { chunk -> favoritesDao.getFavoriteUrisForPaths(chunk) }

    private fun readAndParse(uri: Uri): Result<FavoritesExportFile> {
        return try {
            val contentResolver = context.contentResolver

            val size = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
            if (size > MAX_FILE_SIZE_BYTES) {
                return Result.failure(IllegalArgumentException("File too large (max 10 MB)"))
            }

            val json = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: return Result.failure(IllegalStateException("Cannot read file"))

            val model = gson.fromJson(json, FavoritesExportFile::class.java)
                ?: return Result.failure(JsonParseException("Invalid JSON structure"))

            // S1632: Gson builds the object without the constructor, so a file whose keys do not match
            // - every export written before the fields were pinned with @SerializedName - arrives with
            // nulls in non-null properties. Catch it here; otherwise the first read below throws and the
            // raw Kotlin NPE text becomes the message the user is shown.
            @Suppress("SENSELESS_COMPARISON")
            if (model.version == null || model.favorites == null) {
                return Result.failure(IllegalArgumentException("File is corrupted or invalid"))
            }

            // Version check (major version must match)
            val majorVersion = model.version.substringBefore(".")
            if (majorVersion != SUPPORTED_MAJOR_VERSION) {
                return Result.failure(IllegalArgumentException("Unsupported file version: ${model.version}"))
            }

            Result.success(model)
        } catch (e: JsonParseException) {
            Timber.e(e, "Invalid favorites JSON")
            Result.failure(IllegalArgumentException("File is corrupted or invalid"))
        } catch (e: Exception) {
            Timber.e(e, "Failed to read favorites file")
            Result.failure(e)
        }
    }

    private fun ExportedFavorite.toEntity(localResourceId: Long) = FavoritesEntity(
        uri = uri,
        resourceId = localResourceId,
        displayName = displayName,
        mediaType = mediaType,
        size = size,
        lastKnownPath = uri,
        dateModified = dateModified,
        addedTimestamp = addedTimestamp
    )
}
