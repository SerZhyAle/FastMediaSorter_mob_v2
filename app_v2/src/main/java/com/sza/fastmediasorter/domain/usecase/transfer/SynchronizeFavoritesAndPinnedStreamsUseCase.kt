package com.sza.fastmediasorter.domain.usecase.transfer

import android.app.Activity
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.data.streams.StreamMarksAccountStore
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import com.sza.fastmediasorter.domain.identity.GoogleScope
import com.sza.fastmediasorter.domain.identity.GoogleTokenResult
import com.sza.fastmediasorter.domain.identity.IdentitySignInResult
import com.sza.fastmediasorter.domain.model.ExportedFavorite
import com.sza.fastmediasorter.domain.model.FavoritesConflictStrategy
import com.sza.fastmediasorter.domain.model.FavoritesExportFile
import com.sza.fastmediasorter.domain.model.FavoritesImportPreview
import com.sza.fastmediasorter.domain.model.transfer.DriveTransferFailure
import com.sza.fastmediasorter.domain.model.transfer.FavoritesAndPinsSyncReport
import com.sza.fastmediasorter.domain.model.transfer.IncompatibleTransferFile
import com.sza.fastmediasorter.domain.model.transfer.PinnedStreamsTransferPayload
import com.sza.fastmediasorter.domain.model.transfer.TransferDataKind
import com.sza.fastmediasorter.domain.model.transfer.TransferReport
import com.sza.fastmediasorter.domain.port.StagedFileTransferPort
import com.sza.fastmediasorter.domain.usecase.ImportFavoritesUseCase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * FMSAND-5743: one failure-atomic, concurrency-safe pull-merge-push cycle for favorites and
 * pinned streams over Google Drive.
 *
 * The cycle splits in two because the Drive path requires a user-answered favorites preview:
 * [prepare] pulls and validates both files without writing anything locally or remotely,
 * [commit] re-pulls latest remote state, computes union merges in memory, uploads to Drive
 * with post-upload convergence checks (retrying on concurrent writes), and only then applies
 * both local stores inside one Room transaction. On failure after any Drive upload, previously
 * existing remote bytes are restored best-effort so local and remote state stay consistent.
 *
 * While the stream marks sync is on for any account the pinned half is left out of both steps: the
 * union merge here would bring a removed pin back (STREAM-MARKS-SYNC section 9, item 5).
 */
@Singleton
@Suppress("LongParameterList") // Orchestrates pull, merge, push, staging, and Drive scope policy.
class SynchronizeFavoritesAndPinnedStreamsUseCase @Inject constructor(
    private val getFromDrive: GetTransferFileFromDriveUseCase,
    private val putToDrive: PutTransferFileToDriveUseCase,
    private val buildPayload: BuildTransferPayloadUseCase,
    private val applyPayload: ApplyTransferPayloadUseCase,
    private val importFavorites: ImportFavoritesUseCase,
    private val stagedFiles: StagedFileTransferPort,
    private val streamSourceRepository: StreamSourceRepository,
    private val googleDriveClient: GoogleDriveRestClient,
    private val identityRepository: GoogleIdentityRepository,
    private val scopePolicy: GoogleDriveScopePolicy,
    private val marksAccounts: StreamMarksAccountStore,
) {

    private val gson = Gson()
    private val syncMutex = Mutex()

    /**
     * Pulled state staged for [commit]: the favorites preview with its staged Uri, the raw
     * favorites and pinned bytes, or nulls wherever the remote file does not exist yet.
     */
    data class SyncPreview(
        val favoritesPreview: FavoritesImportPreview?,
        val stagedFavoritesUri: Uri?,
        val favoritesBytes: ByteArray?,
        val pinnedBytes: ByteArray?,
        val pinnedCount: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SyncPreview) return false
            return favoritesPreview == other.favoritesPreview &&
                stagedFavoritesUri == other.stagedFavoritesUri &&
                favoritesBytes.contentEqualsNullable(other.favoritesBytes) &&
                pinnedBytes.contentEqualsNullable(other.pinnedBytes) &&
                pinnedCount == other.pinnedCount
        }

        override fun hashCode(): Int {
            var result = favoritesPreview?.hashCode() ?: 0
            result = HASH_PRIME * result + (stagedFavoritesUri?.hashCode() ?: 0)
            result = HASH_PRIME * result + (favoritesBytes?.contentHashCode() ?: 0)
            result = HASH_PRIME * result + (pinnedBytes?.contentHashCode() ?: 0)
            result = HASH_PRIME * result + pinnedCount
            return result
        }
    }

    private data class PinnedIdentity(
        val url: String,
        val title: String,
        val mediaKind: String
    )

    private data class RemoteSnapshot(
        val favBytes: ByteArray?,
        val favPayload: FavoritesExportFile?,
        val pinnedBytes: ByteArray?,
        val pinnedPayload: PinnedStreamsTransferPayload?
    )

    private data class ConvergedState(
        val effectiveFavBytes: ByteArray?,
        val effectivePinnedBytes: ByteArray?,
        val uploadedFav: Boolean,
        val uploadedPinned: Boolean,
        val initialFavBytes: ByteArray?,
        val initialPinnedBytes: ByteArray?
    )

    private data class MergePlan(
        val mergedFav: FavoritesExportFile,
        val mergedFavBytes: ByteArray,
        val needFavUpload: Boolean,
        val mergedPinned: PinnedStreamsTransferPayload,
        val mergedPinnedBytes: ByteArray,
        val needPinnedUpload: Boolean
    )

    suspend fun ensureAuthenticated(): Boolean =
        googleDriveClient.isAuthenticated() || googleDriveClient.tryRestoreFromStorage()

    suspend fun signIn(activity: Activity): IdentitySignInResult =
        identityRepository.signInPrimary(
            activity,
            scopePolicy.signInScopes,
            preferAccountChooser = true
        )

    suspend fun grantAppFolder(activity: Activity): Boolean =
        identityRepository.grantScopes(activity, setOf(GoogleScope.DRIVE_APPDATA)) is IdentitySignInResult.Success

    /**
     * Signs in and asks for the app folder only where either is missing, for a surface that turns a Drive
     * sync on without running one first. False when the person refused.
     */
    suspend fun authorizeAppFolder(activity: Activity): Boolean {
        val signedIn = ensureAuthenticated() || signIn(activity) is IdentitySignInResult.Success
        if (!signedIn) return false
        val issued = identityRepository.issueAccessToken(setOf(GoogleScope.DRIVE_APPDATA))
        return issued !is GoogleTokenResult.ConsentRequired || grantAppFolder(activity)
    }

    suspend fun prepare(): Result<SyncPreview> = syncMutex.withLock {
        Timber.d("FMSAND-5743: sync prepare started")
        runCatching {
            val includePinned = !marksAccounts.hasEnabledAccount()
            val favoritesBytes = getFromDrive(TransferDataKind.FAVORITES).getOrThrow()
            val pinnedBytes = if (includePinned) {
                getFromDrive(TransferDataKind.PINNED_STREAMS).getOrThrow()
            } else {
                null
            }
            val pinnedPayload = pinnedBytes?.let { parsePinned(it) }
            favoritesBytes?.let { parseFavorites(it) }

            val stagedUri = favoritesBytes?.let { bytes ->
                stagedFiles.stage(TransferDataKind.FAVORITES, bytes)
                    ?: error("favorites staging failed")
            }
            val preview = stagedUri?.let { uri ->
                importFavorites.preview(uri).getOrThrow()
            }
            SyncPreview(
                favoritesPreview = preview,
                stagedFavoritesUri = stagedUri,
                favoritesBytes = favoritesBytes,
                pinnedBytes = pinnedBytes,
                pinnedCount = pinnedPayload?.entries?.size ?: 0
            )
        }.onFailure { it.rethrowIfCancellation() }
    }

    suspend fun commit(preview: SyncPreview): Result<FavoritesAndPinsSyncReport> = syncMutex.withLock {
        Timber.d("FMSAND-5743: sync commit started")
        runCatching {
            val converged = pushMergedWithRetry(includePinned = !marksAccounts.hasEnabledAccount())
            val favUri = stageFavoritesWithRollback(preview, converged)
            applyLocalAtomically(favUri, converged)
        }.onFailure { it.rethrowIfCancellation() }
    }

    private suspend fun pushMergedWithRetry(includePinned: Boolean): ConvergedState {
        var initialFavBytes: ByteArray? = null
        var initialPinnedBytes: ByteArray? = null
        var everUploadedFav = false
        var everUploadedPinned = false

        for (attempt in 0..MAX_CONCURRENT_RETRIES) {
            val remote = fetchAndValidateRemote(includePinned)
            if (attempt == 0) {
                initialFavBytes = remote.favBytes
                initialPinnedBytes = remote.pinnedBytes
            }
            val plan = buildMergePlan(remote, includePinned)
            if (!plan.needFavUpload && !plan.needPinnedUpload) {
                return ConvergedState(
                    effectiveFavBytes = remote.favBytes,
                    effectivePinnedBytes = remote.pinnedBytes,
                    uploadedFav = everUploadedFav,
                    uploadedPinned = everUploadedPinned,
                    initialFavBytes = initialFavBytes,
                    initialPinnedBytes = initialPinnedBytes
                )
            }

            if (plan.needFavUpload) {
                uploadFavoritesOrRollback(plan.mergedFavBytes, everUploadedPinned, initialPinnedBytes)
                everUploadedFav = true
            }
            if (plan.needPinnedUpload) {
                uploadPinnedOrRollback(plan.mergedPinnedBytes, everUploadedFav, initialFavBytes)
                everUploadedPinned = true
            }

            val converged = verifyConvergenceOrRollback(
                plan = plan,
                everUploadedFav = everUploadedFav,
                everUploadedPinned = everUploadedPinned,
                initialFavBytes = initialFavBytes,
                initialPinnedBytes = initialPinnedBytes
            )
            if (converged) {
                return ConvergedState(
                    effectiveFavBytes = remote.favBytes,
                    effectivePinnedBytes = remote.pinnedBytes,
                    uploadedFav = everUploadedFav,
                    uploadedPinned = everUploadedPinned,
                    initialFavBytes = initialFavBytes,
                    initialPinnedBytes = initialPinnedBytes
                )
            }
        }

        rollbackUploadedDrive(everUploadedFav, everUploadedPinned, initialFavBytes, initialPinnedBytes)
        throw DriveTransferFailure("Concurrent sync conflict on Google Drive")
    }

    private suspend fun fetchAndValidateRemote(includePinned: Boolean): RemoteSnapshot {
        val favBytes = getFromDrive(TransferDataKind.FAVORITES).getOrThrow()
        val pinnedBytes = if (includePinned) {
            getFromDrive(TransferDataKind.PINNED_STREAMS).getOrThrow()
        } else {
            null
        }
        val favPayload = favBytes?.let { parseFavorites(it) }
        val pinnedPayload = pinnedBytes?.let { parsePinned(it) }
        return RemoteSnapshot(favBytes, favPayload, pinnedBytes, pinnedPayload)
    }

    private suspend fun buildMergePlan(remote: RemoteSnapshot, includePinned: Boolean): MergePlan {
        val localFav = parseFavorites(buildPayload(TransferDataKind.FAVORITES).getOrThrow())
        // An empty local half with no remote one merges to nothing, so no pinned upload follows.
        val localPinned = if (includePinned) {
            parsePinned(buildPayload(TransferDataKind.PINNED_STREAMS).getOrThrow())
        } else {
            emptyPinnedPayload()
        }
        val mergedFav = mergeFavorites(localFav, remote.favPayload)
        val mergedPinned = mergePinned(localPinned, remote.pinnedPayload)
        val needFavUpload = if (remote.favPayload == null) {
            mergedFav.favorites.isNotEmpty()
        } else {
            mergedFav.favorites.map { it.uri }.toSet() != remote.favPayload.favorites.map { it.uri }.toSet()
        }
        val needPinnedUpload = if (remote.pinnedPayload == null) {
            mergedPinned.entries.isNotEmpty()
        } else {
            pinnedIdentities(mergedPinned) != pinnedIdentities(remote.pinnedPayload)
        }
        return MergePlan(
            mergedFav = mergedFav,
            mergedFavBytes = gson.toJson(mergedFav, FavoritesExportFile::class.java).toByteArray(),
            needFavUpload = needFavUpload,
            mergedPinned = mergedPinned,
            mergedPinnedBytes = gson.toJson(mergedPinned, PinnedStreamsTransferPayload::class.java).toByteArray(),
            needPinnedUpload = needPinnedUpload
        )
    }

    private suspend fun uploadFavoritesOrRollback(
        bytes: ByteArray,
        rollbackPinned: Boolean,
        initialPinnedBytes: ByteArray?
    ) {
        runCatching { putToDrive(TransferDataKind.FAVORITES, bytes).getOrThrow() }
            .onFailure { error ->
                error.rethrowIfCancellation()
                if (rollbackPinned) compensateDrive(TransferDataKind.PINNED_STREAMS, initialPinnedBytes)
            }
            .getOrThrow()
    }

    private suspend fun uploadPinnedOrRollback(
        bytes: ByteArray,
        rollbackFav: Boolean,
        initialFavBytes: ByteArray?
    ) {
        runCatching { putToDrive(TransferDataKind.PINNED_STREAMS, bytes).getOrThrow() }
            .onFailure { error ->
                error.rethrowIfCancellation()
                if (rollbackFav) compensateDrive(TransferDataKind.FAVORITES, initialFavBytes)
            }
            .getOrThrow()
    }

    private suspend fun verifyConvergenceOrRollback(
        plan: MergePlan,
        everUploadedFav: Boolean,
        everUploadedPinned: Boolean,
        initialFavBytes: ByteArray?,
        initialPinnedBytes: ByteArray?
    ): Boolean {
        return runCatching {
            val rereadFavBytes = if (plan.needFavUpload) {
                getFromDrive(TransferDataKind.FAVORITES).getOrThrow()
            } else {
                null
            }
            val rereadPinnedBytes = if (plan.needPinnedUpload) {
                getFromDrive(TransferDataKind.PINNED_STREAMS).getOrThrow()
            } else {
                null
            }
            val favOk = if (plan.needFavUpload) {
                val parsed = rereadFavBytes?.let { parseFavorites(it) }
                parsed != null &&
                    parsed.favorites.map { it.uri }.toSet() == plan.mergedFav.favorites.map { it.uri }.toSet()
            } else {
                true
            }
            val pinnedOk = if (plan.needPinnedUpload) {
                val parsed = rereadPinnedBytes?.let { parsePinned(it) }
                parsed != null && pinnedIdentities(parsed) == pinnedIdentities(plan.mergedPinned)
            } else {
                true
            }
            favOk && pinnedOk
        }.onFailure { error ->
            error.rethrowIfCancellation()
            rollbackUploadedDrive(everUploadedFav, everUploadedPinned, initialFavBytes, initialPinnedBytes)
        }.getOrThrow()
    }

    private suspend fun stageFavoritesWithRollback(
        preview: SyncPreview,
        converged: ConvergedState
    ): Uri? {
        val effectiveFavBytes = converged.effectiveFavBytes
        val canReuseStaged = effectiveFavBytes != null &&
            preview.stagedFavoritesUri != null &&
            preview.favoritesBytes != null &&
            preview.favoritesBytes.contentEquals(effectiveFavBytes)
        return when {
            effectiveFavBytes == null -> null
            canReuseStaged -> preview.stagedFavoritesUri
            else -> runCatching {
                stagedFiles.stage(TransferDataKind.FAVORITES, effectiveFavBytes)
                    ?: error("favorites staging failed")
            }.onFailure { error ->
                error.rethrowIfCancellation()
                rollbackUploadedDrive(
                    converged.uploadedFav,
                    converged.uploadedPinned,
                    converged.initialFavBytes,
                    converged.initialPinnedBytes
                )
            }.getOrThrow()
        }
    }

    private suspend fun applyLocalAtomically(
        favUri: Uri?,
        converged: ConvergedState
    ): FavoritesAndPinsSyncReport = runCatching {
        // Both importers execute inside AppDatabase.withTransaction, so nesting them inside
        // streamSourceRepository.inTransaction makes pinned streams and favorites all-or-nothing.
        streamSourceRepository.inTransaction {
            val pinnedReport = converged.effectivePinnedBytes?.let { bytes ->
                applyPayload(TransferDataKind.PINNED_STREAMS, bytes).getOrThrow()
            } ?: TransferReport.empty(TransferDataKind.PINNED_STREAMS)
            val favoritesReport = favUri?.let { uri ->
                val result = importFavorites(uri, FavoritesConflictStrategy.SKIP)
                if (!result.isSuccess || result.failed > 0) {
                    error(result.errorMessage ?: "favorites apply failed")
                }
                TransferReport(
                    kind = TransferDataKind.FAVORITES,
                    created = result.imported,
                    updated = 0,
                    skipped = result.skipped
                )
            } ?: TransferReport.empty(TransferDataKind.FAVORITES)
            FavoritesAndPinsSyncReport(
                favorites = favoritesReport,
                pinnedStreams = pinnedReport,
                changed = favoritesReport.created + pinnedReport.created + pinnedReport.updated > 0
            )
        }
    }.onFailure { error ->
        error.rethrowIfCancellation()
        rollbackUploadedDrive(
            converged.uploadedFav,
            converged.uploadedPinned,
            converged.initialFavBytes,
            converged.initialPinnedBytes
        )
    }.getOrThrow()

    private suspend fun rollbackUploadedDrive(
        uploadedFav: Boolean,
        uploadedPinned: Boolean,
        initialFavBytes: ByteArray?,
        initialPinnedBytes: ByteArray?
    ) {
        if (uploadedFav) compensateDrive(TransferDataKind.FAVORITES, initialFavBytes)
        if (uploadedPinned) compensateDrive(TransferDataKind.PINNED_STREAMS, initialPinnedBytes)
    }

    private suspend fun compensateDrive(kind: TransferDataKind, previousBytes: ByteArray?) {
        // PutTransferFileToDriveUseCase has no delete verb; restoring only applies when a prior file existed.
        if (previousBytes == null) return
        runCatching { putToDrive(kind, previousBytes).getOrThrow() }
            .onFailure { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Drive sync rollback failed for %s", kind.name)
            }
    }

    private fun mergeFavorites(
        local: FavoritesExportFile,
        remote: FavoritesExportFile?
    ): FavoritesExportFile {
        if (remote == null) return local
        val merged = mutableListOf<ExportedFavorite>()
        val seenUris = LinkedHashSet<String>()
        for (entry in local.favorites) {
            if (seenUris.add(entry.uri)) merged += entry
        }
        // Keep remote entries absent locally (including unresolved ones) so Drive never loses another device's items.
        for (entry in remote.favorites) {
            if (seenUris.add(entry.uri)) merged += entry
        }
        return local.copy(totalCount = merged.size, favorites = merged)
    }

    private fun mergePinned(
        local: PinnedStreamsTransferPayload,
        remote: PinnedStreamsTransferPayload?
    ): PinnedStreamsTransferPayload {
        val merged = mutableListOf<PinnedStreamsTransferPayload.PinnedStreamEntry>()
        val seenUrls = LinkedHashSet<String>()
        remote?.entries?.sortedBy { it.sortIndex }?.forEach { entry ->
            val url = entry.url.trim()
            if (url.isNotEmpty() && seenUrls.add(url)) {
                merged += entry.copy(url = url, sortIndex = merged.size)
            }
        }
        local.entries.sortedBy { it.sortIndex }.forEach { entry ->
            val url = entry.url.trim()
            if (url.isNotEmpty() && seenUrls.add(url)) {
                merged += entry.copy(url = url, sortIndex = merged.size)
            }
        }
        return PinnedStreamsTransferPayload(
            version = TransferDataKind.PINNED_STREAMS.formatVersion,
            kind = TransferDataKind.PINNED_STREAMS.name,
            exportedAt = local.exportedAt,
            entries = merged
        )
    }

    private fun emptyPinnedPayload() = PinnedStreamsTransferPayload(
        version = TransferDataKind.PINNED_STREAMS.formatVersion,
        kind = TransferDataKind.PINNED_STREAMS.name,
        exportedAt = 0L,
        entries = emptyList(),
    )

    private fun pinnedIdentities(payload: PinnedStreamsTransferPayload): List<PinnedIdentity> =
        payload.entries
            .sortedBy { it.sortIndex }
            .mapNotNull { entry ->
                val url = entry.url.trim()
                if (url.isEmpty()) {
                    null
                } else {
                    PinnedIdentity(url = url, title = entry.title.trim(), mediaKind = entry.mediaKind)
                }
            }

    private fun parseFavorites(bytes: ByteArray): FavoritesExportFile {
        val payload = try {
            gson.fromJson(bytes.decodeToString(), FavoritesExportFile::class.java)
        } catch (e: JsonSyntaxException) {
            throw IncompatibleTransferFile(TransferDataKind.FAVORITES, e)
        }

        @Suppress("SENSELESS_COMPARISON")
        val valid = payload != null &&
            payload.version != null &&
            payload.favorites != null &&
            payload.version.substringBefore(".") == SUPPORTED_FAVORITES_MAJOR
        if (!valid) throw IncompatibleTransferFile(TransferDataKind.FAVORITES)
        return payload
    }

    private fun parsePinned(bytes: ByteArray): PinnedStreamsTransferPayload {
        val payload = try {
            gson.fromJson(bytes.decodeToString(), PinnedStreamsTransferPayload::class.java)
        } catch (e: JsonSyntaxException) {
            throw IncompatibleTransferFile(TransferDataKind.PINNED_STREAMS, e)
        }
        val kind = TransferDataKind.PINNED_STREAMS

        @Suppress("SENSELESS_COMPARISON")
        val valid = payload != null &&
            payload.kind != null &&
            payload.entries != null &&
            payload.kind == kind.name &&
            payload.version in 1..kind.formatVersion
        if (!valid) throw IncompatibleTransferFile(kind)
        return payload
    }

    private companion object {
        const val MAX_CONCURRENT_RETRIES = 2
        const val SUPPORTED_FAVORITES_MAJOR = "1"
        const val HASH_PRIME = 31

        fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
            this === other -> true
            this == null || other == null -> false
            else -> this.contentEquals(other)
        }
    }
}
