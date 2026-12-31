package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.MediaScanner
import com.sza.fastmediasorter.domain.usecase.MediaScannerFactory
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.ui.browse.BrowseState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class BrowseFolderCountManagerTest {

    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    private val rootPath = "sftp://host:22/C"

    private fun dir(index: Int, childCount: Int? = null, parent: String = rootPath) = MediaFile(
        name = "Folder$index",
        path = "$parent/Folder$index",
        size = 0L,
        createdDate = 0L,
        type = MediaType.IMAGE,
        isDirectory = true,
        childCount = childCount,
    )

    private fun resource() = createMediaResource(
        name = "C",
        path = rootPath,
        type = ResourceType.SFTP,
        scanSubdirectories = true,
        showSubfoldersAsItems = true,
    )

    private fun createManager(
        scope: TestScope,
        state: MutableStateFlow<BrowseState>,
        scanner: MediaScanner,
        onResolved: (String, String, Int) -> Unit = { _, _, _ -> },
    ): BrowseFolderCountManager {
        val factory = mockk<MediaScannerFactory>()
        every { factory.getScanner(ResourceType.SFTP) } returns scanner
        return BrowseFolderCountManager(
            scope = scope,
            ioDispatcher = dispatcherRule.testDispatcher,
            stateFlow = state,
            mediaScannerFactory = factory,
            callbacks = object : BrowseFolderCountManager.Callbacks {
                override fun updateState(transform: (BrowseState) -> BrowseState) {
                    state.value = transform(state.value)
                }

                override fun onCountResolved(parentPath: String, folderPath: String, count: Int) {
                    onResolved(parentPath, folderPath, count)
                }

                override fun showHiddenFiles(): Boolean = false
            },
            maxConcurrency = MAX_CONCURRENCY,
        )
    }

    @Test
    fun `slow count source delivers folder list before first count completes`() =
        runTest(dispatcherRule.testDispatcher) {
            val folders = listOf(dir(0), dir(1))
            val firstCountGate = CompletableDeferred<Int?>()
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery { scanner.listDirectoryContents(rootPath, any(), any(), any(), any()) } returns folders
            coEvery { scanner.countDirectoryChildren(folders[0].path, any(), any()) } coAnswers {
                firstCountGate.await()
            }
            coEvery { scanner.countDirectoryChildren(folders[1].path, any(), any()) } returns SECOND_COUNT

            val factory = mockk<MediaScannerFactory>()
            every { factory.getScanner(ResourceType.SFTP) } returns scanner
            val state = MutableStateFlow(BrowseState(resource = resource(), isSubfolderMode = true))
            val navManager = BrowseNavigationManager(
                context = mockk<Context>(relaxed = true),
                scope = this,
                ioDispatcher = dispatcherRule.testDispatcher,
                stateFlow = state,
                updateState = { transform -> state.value = transform(state.value) },
                sendEvent = {},
                setLoading = {},
                mediaScannerFactory = factory,
                cancelLoad = {},
                onLoadMediaFiles = {},
                onLoadResource = {},
            )
            val countManager = createManager(this, state, scanner) { parent, path, count ->
                navManager.updateCachedFolderChildCount(parent, path, count)
            }
            navManager.onFolderChanging = { countManager.cancelAll() }

            navManager.enableSubfolderMode()
            runCurrent()

            assertEquals(listOf("Folder0", "Folder1"), state.value.mediaFiles.map { it.name })
            assertNull(state.value.mediaFiles[0].childCount)
            assertNull(state.value.mediaFiles[1].childCount)

            countManager.requestVisibleCounts(0, 1)
            runCurrent()

            assertNull(state.value.mediaFiles[0].childCount)
            assertEquals(SECOND_COUNT, state.value.mediaFiles[1].childCount)

            firstCountGate.complete(FIRST_COUNT)
            advanceUntilIdle()
            assertEquals(FIRST_COUNT, state.value.mediaFiles[0].childCount)
        }

    @Test
    fun `requestVisibleCounts counts only visible folders`() =
        runTest(dispatcherRule.testDispatcher) {
            val folders = (0 until TEN_FOLDERS).map { dir(it) }
            val state = MutableStateFlow(
                BrowseState(
                    resource = resource(),
                    isSubfolderMode = true,
                    currentPath = rootPath,
                    mediaFiles = folders,
                    mediaFilesPath = rootPath,
                )
            )
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery { scanner.countDirectoryChildren(any(), any(), any()) } returns SAMPLE_COUNT
            val manager = createManager(this, state, scanner)

            manager.requestVisibleCounts(0, 2)
            advanceUntilIdle()

            for (i in 0..2) {
                assertEquals(SAMPLE_COUNT, state.value.mediaFiles[i].childCount)
                coVerify(exactly = 1) { scanner.countDirectoryChildren(folders[i].path, any(), any()) }
            }
            for (i in 3 until TEN_FOLDERS) {
                assertNull(state.value.mediaFiles[i].childCount)
                coVerify(exactly = 0) { scanner.countDirectoryChildren(folders[i].path, any(), any()) }
            }
        }

    @Test
    fun `visible folders count in parallel bounded by maxConcurrency`() =
        runTest(dispatcherRule.testDispatcher) {
            val folders = (0 until SIX_FOLDERS).map { dir(it) }
            val state = MutableStateFlow(
                BrowseState(
                    resource = resource(),
                    isSubfolderMode = true,
                    currentPath = rootPath,
                    mediaFiles = folders,
                    mediaFilesPath = rootPath,
                )
            )
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery { scanner.countDirectoryChildren(any(), any(), any()) } coAnswers {
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                try {
                    gate.await()
                    SAMPLE_COUNT
                } finally {
                    active.decrementAndGet()
                }
            }
            val manager = createManager(this, state, scanner)

            manager.requestVisibleCounts(0, SIX_FOLDERS - 1)
            runCurrent()
            assertEquals(MAX_CONCURRENCY, maxActive.get())
            assertEquals(MAX_CONCURRENCY, active.get())

            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(0, active.get())
            assertTrue(state.value.mediaFiles.all { it.childCount == SAMPLE_COUNT })
        }

    @Test
    fun `scrolling away cancels off-screen in-flight counts`() =
        runTest(dispatcherRule.testDispatcher) {
            val folders = (0 until EIGHT_FOLDERS).map { dir(it) }
            val state = MutableStateFlow(
                BrowseState(
                    resource = resource(),
                    isSubfolderMode = true,
                    currentPath = rootPath,
                    mediaFiles = folders,
                    mediaFilesPath = rootPath,
                )
            )
            val cancelledPaths = mutableListOf<String>()
            val oldGate = CompletableDeferred<Int?>()
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery { scanner.countDirectoryChildren(any(), any(), any()) } coAnswers {
                val path = firstArg<String>()
                if (path.endsWith("Folder0") || path.endsWith("Folder1") || path.endsWith("Folder2")) {
                    try {
                        oldGate.await()
                    } catch (e: CancellationException) {
                        cancelledPaths.add(path)
                        throw e
                    }
                } else {
                    SAMPLE_COUNT
                }
            }
            val manager = createManager(this, state, scanner)

            manager.requestVisibleCounts(0, 2)
            runCurrent()
            manager.requestVisibleCounts(5, 7)
            advanceUntilIdle()

            assertEquals(3, cancelledPaths.size)
            assertNull(state.value.mediaFiles[0].childCount)
            assertEquals(SAMPLE_COUNT, state.value.mediaFiles[5].childCount)
            assertEquals(SAMPLE_COUNT, state.value.mediaFiles[6].childCount)
            assertEquals(SAMPLE_COUNT, state.value.mediaFiles[7].childCount)
        }

    @Test
    fun `cancelAll stops pending counts and ignores late non-cancellable completion`() =
        runTest(dispatcherRule.testDispatcher) {
            val folder = dir(0)
            val state = MutableStateFlow(
                BrowseState(
                    resource = resource(),
                    isSubfolderMode = true,
                    currentPath = rootPath,
                    mediaFiles = listOf(folder),
                    mediaFilesPath = rootPath,
                )
            )
            val lateGate = CompletableDeferred<Int?>()
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery { scanner.countDirectoryChildren(folder.path, any(), any()) } coAnswers {
                withContext(NonCancellable) { lateGate.await() }
            }
            val manager = createManager(this, state, scanner)

            manager.requestVisibleCounts(0, 0)
            runCurrent()
            manager.cancelAll()
            lateGate.complete(FIRST_COUNT)
            advanceUntilIdle()

            assertNull(state.value.mediaFiles[0].childCount)
        }

    @Test
    fun `returning to cached folder shows known list and resolved counts immediately without relisting`() =
        runTest(dispatcherRule.testDispatcher) {
            val rootFolders = listOf(dir(0), dir(1))
            val childPath = rootFolders[0].path
            val childItems = listOf(dir(9, parent = childPath))
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery { scanner.listDirectoryContents(rootPath, any(), any(), any(), any()) } returns rootFolders
            coEvery { scanner.listDirectoryContents(childPath, any(), any(), any(), any()) } returns childItems
            coEvery { scanner.countDirectoryChildren(rootFolders[0].path, any(), any()) } returns FIRST_COUNT
            coEvery { scanner.countDirectoryChildren(rootFolders[1].path, any(), any()) } returns SECOND_COUNT

            val factory = mockk<MediaScannerFactory>()
            every { factory.getScanner(ResourceType.SFTP) } returns scanner
            val state = MutableStateFlow(
                BrowseState(
                    resource = resource(),
                    isSubfolderMode = true,
                    currentPath = rootPath,
                    mediaFiles = rootFolders,
                    mediaFilesPath = rootPath,
                )
            )
            var loading = true
            val navManager = BrowseNavigationManager(
                context = mockk<Context>(relaxed = true),
                scope = this,
                ioDispatcher = dispatcherRule.testDispatcher,
                stateFlow = state,
                updateState = { transform -> state.value = transform(state.value) },
                sendEvent = {},
                setLoading = { loading = it },
                mediaScannerFactory = factory,
                cancelLoad = {},
                onLoadMediaFiles = {},
                onLoadResource = {},
            )
            navManager.seedDirectoryCache(rootPath, rootFolders)
            val countManager = createManager(this, state, scanner) { parent, path, count ->
                navManager.updateCachedFolderChildCount(parent, path, count)
            }
            navManager.onFolderChanging = { countManager.cancelAll() }

            countManager.requestVisibleCounts(0, 1)
            advanceUntilIdle()
            assertEquals(FIRST_COUNT, state.value.mediaFiles[0].childCount)

            navManager.navigateToFolder(state.value.mediaFiles[0])
            advanceUntilIdle()
            assertEquals(childPath, state.value.currentPath)

            val movedBack = navManager.navigateBack()
            assertTrue(movedBack)
            assertFalse(loading)
            assertEquals(listOf("Folder0", "Folder1"), state.value.mediaFiles.map { it.name })
            assertEquals(FIRST_COUNT, state.value.mediaFiles[0].childCount)
            assertEquals(SECOND_COUNT, state.value.mediaFiles[1].childCount)
            coVerify(exactly = 0) { scanner.listDirectoryContents(rootPath, any(), any(), any(), any()) }
        }

    private companion object {
        const val MAX_CONCURRENCY = 3
        const val FIRST_COUNT = 7
        const val SECOND_COUNT = 14
        const val SAMPLE_COUNT = 5
        const val SIX_FOLDERS = 6
        const val EIGHT_FOLDERS = 8
        const val TEN_FOLDERS = 10
    }
}
