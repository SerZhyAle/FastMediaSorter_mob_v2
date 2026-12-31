package com.sza.fastmediasorter.ui.browse.loading

import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.MetadataState
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.GetMediaFilesUseCase
import com.sza.fastmediasorter.domain.usecase.SizeFilter
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BrowseLoadingManagerLargeListTest {

    private companion object {
        const val RESOURCE_ID = 5762L
        const val THRESHOLD = 3
        const val LARGE_COUNT = 5
        const val SMALL_COUNT = 2
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val getMediaFilesUseCase: GetMediaFilesUseCase = mockk()
    private val favoritesUseCase: FavoritesUseCase = mockk {
        coEvery { getFavoritesForPaths(any()) } returns emptyMap()
    }
    private val manager = BrowseLoadingManager(
        getMediaFilesUseCase = getMediaFilesUseCase,
        favoritesUseCase = favoritesUseCase,
        resourceId = RESOURCE_ID,
        viewModelScope = scope,
        ioDispatcher = Dispatchers.Unconfined,
        paginationThreshold = THRESHOLD,
    )

    @After
    fun tearDown() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        MediaFilesCacheManager.clearAllCaches()
    }

    @Test
    fun `large unsorted SFTP scan emits state once after sorting instead of twice`() = runBlocking {
        val unsorted = (LARGE_COUNT downTo 1).map { file("photo_$it.jpg") }
        mockFlowEmission(unsorted)

        val stateEmissions = mutableListOf<List<MediaFile>>()
        val callbacks = recordingCallbacks(stateEmissions)

        manager.loadFilesStandard(scanRequest(), callbacks)

        assertEquals(1, stateEmissions.size)
        assertEquals(
            (1..LARGE_COUNT).map { "photo_$it.jpg" },
            stateEmissions.single().map { it.name },
        )
    }

    @Test
    fun `early partial progressive batch is still emitted before final sorted batch`() = runBlocking {
        val partialBatch = (1..SMALL_COUNT).map { file("part_$it.jpg", MetadataState.PARTIAL) }
        val fullUnsorted = (LARGE_COUNT downTo 1).map { file("full_$it.jpg", MetadataState.COMPLETE) }
        every {
            getMediaFilesUseCase(
                resource = any(),
                sortMode = any(),
                sizeFilter = any(),
                useChunkedLoading = any(),
                maxFiles = any(),
                showHiddenFiles = any(),
                onProgress = any(),
                currentPath = any(),
                isSubfolderMode = any(),
                forceFullScan = any(),
                progressiveLoading = any(),
            )
        } returns flowOf(partialBatch, fullUnsorted)

        val stateEmissions = mutableListOf<List<MediaFile>>()
        val callbacks = recordingCallbacks(stateEmissions)

        manager.loadFilesStandard(scanRequest(ResourceType.SMB), callbacks)

        // Batch 1 = early PARTIAL preview, Batch 2 = final sorted list (unsorted full list skipped).
        assertEquals(2, stateEmissions.size)
        assertEquals(partialBatch.map { it.name }, stateEmissions[0].map { it.name })
        assertEquals((1..LARGE_COUNT).map { "full_$it.jpg" }, stateEmissions[1].map { it.name })
    }

    private fun mockFlowEmission(files: List<MediaFile>) {
        every {
            getMediaFilesUseCase(
                resource = any(),
                sortMode = any(),
                sizeFilter = any(),
                useChunkedLoading = any(),
                maxFiles = any(),
                showHiddenFiles = any(),
                onProgress = any(),
                currentPath = any(),
                isSubfolderMode = any(),
                forceFullScan = any(),
                progressiveLoading = any(),
            )
        } returns flowOf(files)
    }

    private fun scanRequest(type: ResourceType = ResourceType.SFTP): BrowseLoadingManager.StandardScanRequest {
        val resource: MediaResource = mockk(relaxed = true) {
            every { id } returns RESOURCE_ID
            every { name } returns "PHOTO"
            every { path } returns "sftp://host/PHOTO"
            every { this@mockk.type } returns type
            every { supportedMediaTypes } returns setOf(MediaType.IMAGE)
        }
        return BrowseLoadingManager.StandardScanRequest(
            resource = resource,
            sortMode = SortMode.NAME_ASC,
            sizeFilter = SizeFilter(0L, Long.MAX_VALUE, 0L, Long.MAX_VALUE, 0L, Long.MAX_VALUE),
            shouldStopScan = AtomicBoolean(false),
            showHiddenFiles = false,
        )
    }

    private fun recordingCallbacks(
        stateEmissions: MutableList<List<MediaFile>>,
    ): BrowseLoadingManager.LoadingCallbacks = object : BrowseLoadingManager.LoadingCallbacks {
        override suspend fun updateLoadingProgress(progress: Int) = Unit
        override suspend fun updateState(
            mediaFiles: List<MediaFile>,
            loadingProgress: Int,
            totalFileCount: Int,
            isScanCancellable: Boolean,
        ) {
            stateEmissions.add(mediaFiles)
        }
        override fun setLoading(loading: Boolean) = Unit
        override suspend fun handleLoadingError(resource: MediaResource, error: Throwable) = Unit
        override suspend fun updateResourceMetadata(resource: MediaResource, fileCount: Int, subfolderCount: Int) = Unit
        override suspend fun onFilesLoaded(resource: MediaResource, files: List<MediaFile>) = Unit
        override fun startFileObserver() = Unit
        override fun sortFiles(files: List<MediaFile>, sortMode: SortMode, forceSort: Boolean): List<MediaFile> =
            files.sortedBy { it.name }
    }

    private fun file(name: String, metadataState: MetadataState = MetadataState.COMPLETE) = MediaFile(
        name = name,
        path = "sftp://host/PHOTO/$name",
        type = MediaType.IMAGE,
        size = 1L,
        createdDate = 0L,
        metadataState = metadataState,
    )
}
