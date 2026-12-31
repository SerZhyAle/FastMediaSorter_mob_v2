package com.sza.fastmediasorter.domain.usecase.transfer

import android.net.Uri
import com.google.gson.Gson
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.data.streams.StreamMarksAccountStore
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import com.sza.fastmediasorter.domain.model.ExportedFavorite
import com.sza.fastmediasorter.domain.model.FavoritesConflictStrategy
import com.sza.fastmediasorter.domain.model.FavoritesExportFile
import com.sza.fastmediasorter.domain.model.FavoritesImportPreview
import com.sza.fastmediasorter.domain.model.FavoritesImportResult
import com.sza.fastmediasorter.domain.model.transfer.DriveTransferFailure
import com.sza.fastmediasorter.domain.model.transfer.IncompatibleTransferFile
import com.sza.fastmediasorter.domain.model.transfer.PinnedStreamsTransferPayload
import com.sza.fastmediasorter.domain.model.transfer.TransferDataKind
import com.sza.fastmediasorter.domain.model.transfer.TransferReport
import com.sza.fastmediasorter.domain.port.StagedFileTransferPort
import com.sza.fastmediasorter.domain.usecase.ImportFavoritesUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * FMSAND-5743: failure atomicity, rollback compensation, idempotency, and concurrent two-device
 * convergence tests for [SynchronizeFavoritesAndPinnedStreamsUseCase].
 */
class SynchronizeFavoritesAndPinnedStreamsUseCaseTest {

    private val gson = Gson()
    private val getFromDrive = mockk<GetTransferFileFromDriveUseCase>()
    private val putToDrive = mockk<PutTransferFileToDriveUseCase>()
    private val buildPayload = mockk<BuildTransferPayloadUseCase>()
    private val applyPayload = mockk<ApplyTransferPayloadUseCase>()
    private val importFavorites = mockk<ImportFavoritesUseCase>()
    private val stagedFiles = mockk<StagedFileTransferPort>()
    private val streamSourceRepository = mockk<StreamSourceRepository>()
    private val mockUri = mockk<Uri>()
    private val marksAccounts = mockk<StreamMarksAccountStore>()

    private lateinit var useCase: SynchronizeFavoritesAndPinnedStreamsUseCase

    @Before
    fun setUp() {
        coEvery { streamSourceRepository.inTransaction(any<suspend () -> Any?>()) } coAnswers {
            firstArg<suspend () -> Any?>().invoke()
        }
        coEvery { stagedFiles.stage(any(), any()) } returns mockUri
        coEvery { importFavorites.preview(any()) } returns Result.success(
            FavoritesImportPreview(
                sourceDevice = "dev",
                exportDate = "2026-12-21T00:00:00Z",
                totalInFile = 1,
                alreadyExisting = 0,
                willBeAdded = 1
            )
        )
        coEvery { putToDrive(any(), any()) } returns Result.success(Unit)
        coEvery { marksAccounts.hasEnabledAccount() } returns false

        useCase = SynchronizeFavoritesAndPinnedStreamsUseCase(
            getFromDrive = getFromDrive,
            putToDrive = putToDrive,
            buildPayload = buildPayload,
            applyPayload = applyPayload,
            importFavorites = importFavorites,
            stagedFiles = stagedFiles,
            streamSourceRepository = streamSourceRepository,
            googleDriveClient = mockk<GoogleDriveRestClient>(relaxed = true),
            identityRepository = mockk<GoogleIdentityRepository>(relaxed = true),
            scopePolicy = mockk<GoogleDriveScopePolicy>(relaxed = true),
            marksAccounts = marksAccounts
        )
    }

    @Test
    fun `absent remote files leave local appliers uncalled and upload local non-empty state`() = runTest {
        val localFavBytes = favBytes(listOf(favorite("content://a")))
        val localPinnedBytes = pinnedBytes(listOf(pinnedEntry("https://stream/1", "One", 0)))
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } returnsMany listOf(
            Result.success(null),
            Result.success(null),
            Result.success(localFavBytes)
        )
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returnsMany listOf(
            Result.success(null),
            Result.success(null),
            Result.success(localPinnedBytes)
        )
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(localFavBytes)
        coEvery { buildPayload(TransferDataKind.PINNED_STREAMS) } returns Result.success(localPinnedBytes)

        val preview = useCase.prepare().getOrThrow()
        val report = useCase.commit(preview).getOrThrow()

        assertFalse(report.changed)
        coVerify(exactly = 1) { putToDrive(TransferDataKind.FAVORITES, any()) }
        coVerify(exactly = 1) { putToDrive(TransferDataKind.PINNED_STREAMS, any()) }
        coVerify(exactly = 0) { applyPayload(any(), any()) }
        coVerify(exactly = 0) { importFavorites(any(), any()) }
    }

    @Test
    fun `absent remote files with empty local state upload nothing and report unchanged`() = runTest {
        val emptyFav = favBytes(emptyList())
        val emptyPinned = pinnedBytes(emptyList())
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } returns Result.success(null)
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returns Result.success(null)
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(emptyFav)
        coEvery { buildPayload(TransferDataKind.PINNED_STREAMS) } returns Result.success(emptyPinned)

        val preview = useCase.prepare().getOrThrow()
        val report = useCase.commit(preview).getOrThrow()

        assertFalse(report.changed)
        coVerify(exactly = 0) { putToDrive(any(), any()) }
        coVerify(exactly = 0) { applyPayload(any(), any()) }
        coVerify(exactly = 0) { importFavorites(any(), any()) }
    }

    @Test
    fun `converged rerun skips Drive uploads and reports no changes`() = runTest {
        val fav = favBytes(listOf(favorite("content://a")))
        val pinned = pinnedBytes(listOf(pinnedEntry("https://stream/1", "One", 0)))
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } returns Result.success(fav)
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returns Result.success(pinned)
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(fav)
        coEvery { buildPayload(TransferDataKind.PINNED_STREAMS) } returns Result.success(pinned)
        coEvery { applyPayload(TransferDataKind.PINNED_STREAMS, any()) } returns Result.success(
            TransferReport(TransferDataKind.PINNED_STREAMS, created = 0, updated = 0, skipped = 1)
        )
        coEvery { importFavorites(mockUri, FavoritesConflictStrategy.SKIP) } returns FavoritesImportResult(
            imported = 0,
            skipped = 1,
            failed = 0,
            unresolved = 0,
            details = emptyList(),
            isSuccess = true
        )

        val preview = useCase.prepare().getOrThrow()
        val report = useCase.commit(preview).getOrThrow()

        assertFalse(report.changed)
        assertEquals(1, report.favorites.skipped)
        assertEquals(1, report.pinnedStreams.skipped)
        coVerify(exactly = 0) { putToDrive(any(), any()) }
    }

    @Test
    fun `failed favorites upload leaves local transaction uncalled and skips pinned upload`() = runTest {
        val remoteFav = favBytes(listOf(favorite("content://remote")))
        val localFav = favBytes(listOf(favorite("content://local")))
        val remotePinned = pinnedBytes(listOf(pinnedEntry("https://stream/remote", "R", 0)))
        val localPinned = pinnedBytes(listOf(pinnedEntry("https://stream/local", "L", 0)))
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } returns Result.success(remoteFav)
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returns Result.success(remotePinned)
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(localFav)
        coEvery { buildPayload(TransferDataKind.PINNED_STREAMS) } returns Result.success(localPinned)
        coEvery { putToDrive(TransferDataKind.FAVORITES, any()) } returns Result.failure(
            DriveTransferFailure("quota exceeded")
        )

        val preview = useCase.prepare().getOrThrow()
        val result = useCase.commit(preview)

        assertTrue(result.isFailure)
        coVerify(exactly = 0) { putToDrive(TransferDataKind.PINNED_STREAMS, any()) }
        coVerify(exactly = 0) { streamSourceRepository.inTransaction(any<suspend () -> Any?>()) }
    }

    @Test
    fun `failed pinned upload rolls back favorites on Drive and leaves local transaction uncalled`() = runTest {
        val remoteFav = favBytes(listOf(favorite("content://remote")))
        val localFav = favBytes(listOf(favorite("content://local")))
        val remotePinned = pinnedBytes(listOf(pinnedEntry("https://stream/remote", "R", 0)))
        val localPinned = pinnedBytes(listOf(pinnedEntry("https://stream/local", "L", 0)))
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } returns Result.success(remoteFav)
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returns Result.success(remotePinned)
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(localFav)
        coEvery { buildPayload(TransferDataKind.PINNED_STREAMS) } returns Result.success(localPinned)
        coEvery { putToDrive(TransferDataKind.FAVORITES, any()) } returns Result.success(Unit)
        coEvery { putToDrive(TransferDataKind.PINNED_STREAMS, any()) } returns Result.failure(
            DriveTransferFailure("network error")
        )

        val preview = useCase.prepare().getOrThrow()
        val result = useCase.commit(preview)

        assertTrue(result.isFailure)
        coVerify(exactly = 1) { putToDrive(TransferDataKind.FAVORITES, remoteFav) }
        coVerify(exactly = 0) { streamSourceRepository.inTransaction(any<suspend () -> Any?>()) }
    }

    @Test
    fun `failed local favorites apply throws out of transaction and rolls back uploaded Drive files`() = runTest {
        val remoteFav = favBytes(listOf(favorite("content://remote")))
        val localFav = favBytes(listOf(favorite("content://local")))
        val mergedFav = favBytes(listOf(favorite("content://local"), favorite("content://remote")))
        val remotePinned = pinnedBytes(listOf(pinnedEntry("https://stream/remote", "R", 0)))
        val localPinned = pinnedBytes(listOf(pinnedEntry("https://stream/local", "L", 0)))
        val mergedPinned = pinnedBytes(
            listOf(pinnedEntry("https://stream/remote", "R", 0), pinnedEntry("https://stream/local", "L", 1))
        )
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } returnsMany listOf(
            Result.success(remoteFav),
            Result.success(remoteFav),
            Result.success(mergedFav)
        )
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returnsMany listOf(
            Result.success(remotePinned),
            Result.success(remotePinned),
            Result.success(mergedPinned)
        )
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(localFav)
        coEvery { buildPayload(TransferDataKind.PINNED_STREAMS) } returns Result.success(localPinned)
        coEvery { applyPayload(TransferDataKind.PINNED_STREAMS, any()) } returns Result.success(
            TransferReport(TransferDataKind.PINNED_STREAMS, created = 1, updated = 0, skipped = 0)
        )
        coEvery { importFavorites(mockUri, FavoritesConflictStrategy.SKIP) } returns FavoritesImportResult(
            imported = 0,
            skipped = 0,
            failed = 1,
            unresolved = 0,
            details = emptyList(),
            isSuccess = true,
            errorMessage = "insert failed"
        )

        val preview = useCase.prepare().getOrThrow()
        val result = useCase.commit(preview)

        assertTrue(result.isFailure)
        coVerify(exactly = 1) { putToDrive(TransferDataKind.FAVORITES, remoteFav) }
        coVerify(exactly = 1) { putToDrive(TransferDataKind.PINNED_STREAMS, remotePinned) }
    }

    @Test
    fun `concurrent update between prepare and commit merges and preserves unresolved remote favorites`() = runTest {
        val initialRemoteFav = favBytes(listOf(favorite("content://from-b")))
        val concurrentRemoteFav = favBytes(
            listOf(favorite("content://from-b"), favorite("content://unresolved-on-a"))
        )
        val localFav = favBytes(listOf(favorite("content://local-a")))
        val emptyPinned = pinnedBytes(emptyList())
        val uploadedFavCaptures = mutableListOf<ByteArray>()
        var favReadCount = 0
        coEvery { putToDrive(TransferDataKind.FAVORITES, capture(uploadedFavCaptures)) } returns Result.success(Unit)
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } answers {
            favReadCount++
            when {
                uploadedFavCaptures.isNotEmpty() -> Result.success(uploadedFavCaptures.last())
                favReadCount == 1 -> Result.success(initialRemoteFav)
                else -> Result.success(concurrentRemoteFav)
            }
        }
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returns Result.success(emptyPinned)
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(localFav)
        coEvery { buildPayload(TransferDataKind.PINNED_STREAMS) } returns Result.success(emptyPinned)
        coEvery { applyPayload(TransferDataKind.PINNED_STREAMS, any()) } returns Result.success(
            TransferReport.empty(TransferDataKind.PINNED_STREAMS)
        )
        coEvery { importFavorites(mockUri, FavoritesConflictStrategy.SKIP) } returns FavoritesImportResult(
            imported = 1,
            skipped = 1,
            failed = 0,
            unresolved = 1,
            details = emptyList(),
            isSuccess = true
        )

        val preview = useCase.prepare().getOrThrow()
        val report = useCase.commit(preview).getOrThrow()

        assertTrue(report.changed)
        assertEquals(1, uploadedFavCaptures.size)
        val uploaded = gson.fromJson(uploadedFavCaptures.first().decodeToString(), FavoritesExportFile::class.java)
        assertEquals(
            setOf("content://local-a", "content://from-b", "content://unresolved-on-a"),
            uploaded.favorites.map { it.uri }.toSet()
        )
    }

    @Test
    fun `concurrent overwrite detected after upload retries and converges`() = runTest {
        val remoteFav = favBytes(listOf(favorite("content://b1")))
        val localFav = favBytes(listOf(favorite("content://a1")))
        val concurrentOverwriteFav = favBytes(listOf(favorite("content://b2")))
        val convergedFav = favBytes(listOf(favorite("content://a1"), favorite("content://b2")))
        val emptyPinned = pinnedBytes(emptyList())
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } returnsMany listOf(
            Result.success(remoteFav),
            Result.success(remoteFav),
            Result.success(concurrentOverwriteFav),
            Result.success(concurrentOverwriteFav),
            Result.success(convergedFav)
        )
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returns Result.success(emptyPinned)
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(localFav)
        coEvery { buildPayload(TransferDataKind.PINNED_STREAMS) } returns Result.success(emptyPinned)
        coEvery { applyPayload(TransferDataKind.PINNED_STREAMS, any()) } returns Result.success(
            TransferReport.empty(TransferDataKind.PINNED_STREAMS)
        )
        coEvery { importFavorites(mockUri, FavoritesConflictStrategy.SKIP) } returns FavoritesImportResult(
            imported = 1,
            skipped = 0,
            failed = 0,
            unresolved = 0,
            details = emptyList(),
            isSuccess = true
        )

        val preview = useCase.prepare().getOrThrow()
        val report = useCase.commit(preview).getOrThrow()

        assertTrue(report.changed)
        coVerify(exactly = 2) { putToDrive(TransferDataKind.FAVORITES, any()) }
    }

    @Test
    fun `persistent concurrent conflict exhausts retries without modifying local stores`() = runTest {
        val remoteFav = favBytes(listOf(favorite("content://b")))
        val conflictingFav = favBytes(listOf(favorite("content://c")))
        val localFav = favBytes(listOf(favorite("content://a")))
        val emptyPinned = pinnedBytes(emptyList())
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } returnsMany listOf(
            Result.success(remoteFav),
            Result.success(remoteFav),
            Result.success(conflictingFav),
            Result.success(remoteFav),
            Result.success(conflictingFav),
            Result.success(remoteFav),
            Result.success(conflictingFav)
        )
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returns Result.success(emptyPinned)
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(localFav)
        coEvery { buildPayload(TransferDataKind.PINNED_STREAMS) } returns Result.success(emptyPinned)

        val preview = useCase.prepare().getOrThrow()
        val result = useCase.commit(preview)

        assertTrue(result.exceptionOrNull() is DriveTransferFailure)
        coVerify(exactly = 0) { streamSourceRepository.inTransaction(any<suspend () -> Any?>()) }
        coVerify(exactly = 1) { putToDrive(TransferDataKind.FAVORITES, remoteFav) }
    }

    @Test
    fun `incompatible remote payload fails before any local or remote write`() = runTest {
        val newerPinned = """{"version":99,"kind":"PINNED_STREAMS","exportedAt":0,"entries":[]}""".toByteArray()
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } returns Result.success(null)
        coEvery { getFromDrive(TransferDataKind.PINNED_STREAMS) } returns Result.success(newerPinned)

        val result = useCase.prepare()

        assertTrue(result.exceptionOrNull() is IncompatibleTransferFile)
        coVerify(exactly = 0) { putToDrive(any(), any()) }
        coVerify(exactly = 0) { streamSourceRepository.inTransaction(any<suspend () -> Any?>()) }
    }

    @Test
    fun `with a marks account on the pinned file is neither read nor written`() = runTest {
        val remoteFav = favBytes(listOf(favorite("content://remote")))
        val localFav = favBytes(listOf(favorite("content://local")))
        val uploaded = mutableListOf<ByteArray>()
        coEvery { marksAccounts.hasEnabledAccount() } returns true
        coEvery { putToDrive(TransferDataKind.FAVORITES, capture(uploaded)) } returns Result.success(Unit)
        coEvery { getFromDrive(TransferDataKind.FAVORITES) } answers {
            Result.success(uploaded.lastOrNull() ?: remoteFav)
        }
        coEvery { buildPayload(TransferDataKind.FAVORITES) } returns Result.success(localFav)
        coEvery { importFavorites(mockUri, FavoritesConflictStrategy.SKIP) } returns FavoritesImportResult(
            imported = 1,
            skipped = 1,
            failed = 0,
            unresolved = 0,
            details = emptyList(),
            isSuccess = true
        )

        val preview = useCase.prepare().getOrThrow()
        val report = useCase.commit(preview).getOrThrow()

        assertEquals(0, preview.pinnedCount)
        assertEquals(1, report.favorites.created)
        coVerify(exactly = 0) { getFromDrive(TransferDataKind.PINNED_STREAMS) }
        coVerify(exactly = 0) { putToDrive(TransferDataKind.PINNED_STREAMS, any()) }
        coVerify(exactly = 0) { buildPayload(TransferDataKind.PINNED_STREAMS) }
        coVerify(exactly = 0) { applyPayload(any(), any()) }
    }

    private fun favBytes(items: List<ExportedFavorite>): ByteArray = gson.toJson(
        FavoritesExportFile(
            version = "1.0",
            exportDate = "2026-12-21T00:00:00Z",
            appVersion = "1.0",
            deviceName = "test",
            totalCount = items.size,
            favorites = items
        ),
        FavoritesExportFile::class.java
    ).toByteArray()

    private fun pinnedBytes(entries: List<PinnedStreamsTransferPayload.PinnedStreamEntry>): ByteArray = gson.toJson(
        PinnedStreamsTransferPayload(
            version = 1,
            kind = TransferDataKind.PINNED_STREAMS.name,
            exportedAt = 0L,
            entries = entries
        ),
        PinnedStreamsTransferPayload::class.java
    ).toByteArray()

    private fun favorite(uri: String) = ExportedFavorite(
        uri = uri,
        resourceId = 1L,
        resourceName = "Local",
        resourcePath = "/local",
        displayName = uri,
        mediaType = 0,
        size = 10L,
        dateModified = 0L,
        addedTimestamp = 0L
    )

    private fun pinnedEntry(url: String, title: String, sortIndex: Int) =
        PinnedStreamsTransferPayload.PinnedStreamEntry(
            url = url,
            title = title,
            mediaKind = "AUDIO",
            sortIndex = sortIndex
        )
}
