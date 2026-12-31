package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.core.capability.RemoteSourceId
import com.sza.fastmediasorter.data.mutation.InMemoryMutationJournal
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.MediaScanner
import com.sza.fastmediasorter.domain.usecase.MediaScannerFactory
import com.sza.fastmediasorter.domain.usecase.ResolveScanFilterUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.testing.withPinnedPoolDispatchers
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.cache.BrowseCacheManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BrowseSubfolderAndFilterBugfixTest {

    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `buildResourceInfo uses item plural when subfolder listing has directories and file plural for files`() {
        val utility = BrowseUtilityManager(context)
        val resource = createMediaResource(
            name = "LAB Evening",
            path = "sftp://host:22/LAB Evening",
            type = ResourceType.SFTP,
        )
        val rootSubfoldersState = BrowseState(
            resource = resource,
            isSubfolderMode = true,
            currentPath = "sftp://host:22/LAB Evening",
            totalFileCount = SUBFOLDER_ROOT_COUNT,
            mediaFiles = listOf(dirItem("photos", "sftp://host:22/LAB Evening/photos")),
        )
        val leafFolderState = BrowseState(
            resource = resource,
            isSubfolderMode = true,
            currentPath = "sftp://host:22/LAB Evening/photos",
            pathStack = listOf("sftp://host:22/LAB Evening"),
            currentFolderName = "photos",
            totalFileCount = SUBFOLDER_PHOTOS_COUNT,
            mediaFiles = listOf(fileItem("a.jpg", "sftp://host:22/LAB Evening/photos/a.jpg")),
        )

        val rootInfo = utility.buildResourceInfo(rootSubfoldersState)
        val photosInfo = utility.buildResourceInfo(leafFolderState)

        assertTrue(rootInfo.contains("($SUBFOLDER_ROOT_COUNT items)"))
        assertTrue(photosInfo.contains("($SUBFOLDER_PHOTOS_COUNT files)"))
        assertTrue(photosInfo.contains("LAB Evening > photos"))
    }

    @Test
    fun `navigateToFolder updates count per subfolder, avoids duplicate path, and keeps subfolder mode`() =
        runTest(dispatcherRule.testDispatcher) {
            val rootPath = "sftp://host:22/LAB Evening"
            val photosPath = "$rootPath/photos"
            val deepPath = "$rootPath/tree-deep"
            val resource = createMediaResource(
                name = "LAB Evening",
                path = rootPath,
                type = ResourceType.SFTP,
                scanSubdirectories = true,
                showSubfoldersAsItems = true,
            )
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery {
                scanner.listDirectoryContents(photosPath, any(), any(), any(), any())
            } returns listOf(
                fileItem("1.jpg", "$photosPath/1.jpg"),
                fileItem("2.jpg", "$photosPath/2.jpg"),
            )
            coEvery {
                scanner.listDirectoryContents(deepPath, any(), any(), any(), any())
            } returns listOf(dirItem("sub", "$deepPath/sub"))
            coEvery {
                scanner.listDirectoryContents(rootPath, any(), any(), any(), any())
            } returns listOf(dirItem("photos", photosPath), dirItem("tree-deep", deepPath))
            val scannerFactory = mockk<MediaScannerFactory>()
            every { scannerFactory.getScanner(ResourceType.SFTP) } returns scanner

            val state = MutableStateFlow(
                BrowseState(
                    resource = resource,
                    isSubfolderMode = true,
                    currentPath = rootPath,
                    totalFileCount = SUBFOLDER_ROOT_COUNT,
                    filteredOutCount = STALE_FILTERED_COUNT,
                )
            )
            val manager = BrowseNavigationManager(
                context = context,
                scope = TestScope(dispatcherRule.testDispatcher),
                ioDispatcher = dispatcherRule.testDispatcher,
                stateFlow = state,
                updateState = { transform -> state.value = transform(state.value) },
                sendEvent = {},
                setLoading = {},
                mediaScannerFactory = scannerFactory,
                cancelLoad = {},
                onLoadMediaFiles = {},
                onLoadResource = {},
            )

            // The manager hashes every listing on a hard-coded Default pool.
            withPinnedPoolDispatchers(dispatcherRule.testDispatcher) {
                manager.navigateToFolder(dirItem("photos", photosPath))
                advanceUntilIdle()
                assertEquals(2, state.value.totalFileCount)
                assertEquals(0, state.value.filteredOutCount)
                assertEquals("photos", state.value.currentFolderName)
                assertEquals(listOf(rootPath), state.value.pathStack)

                manager.navigateToFolder("$photosPath/")
                advanceUntilIdle()
                assertEquals(listOf(rootPath), state.value.pathStack)
                assertEquals("photos", state.value.currentFolderName)

                assertTrue(manager.navigateBack())
                advanceUntilIdle()
                assertTrue(state.value.isSubfolderMode)
                assertNull(state.value.currentPath)
                assertEquals(2, state.value.totalFileCount)

                manager.navigateToFolder(dirItem("tree-deep", deepPath))
                advanceUntilIdle()
                assertEquals(1, state.value.totalFileCount)
            }
        }

    @Test
    fun `quick navigation cancels previous slow listing and preserves active folder and loading state`() =
        runTest(dispatcherRule.testDispatcher) {
            val rootPath = "sftp://host:22/LAB Evening"
            val slowPath = "$rootPath/slow"
            val fastPath = "$rootPath/fast"
            val resource = createMediaResource(
                name = "LAB Evening",
                path = rootPath,
                type = ResourceType.SFTP,
                scanSubdirectories = true,
                showSubfoldersAsItems = true,
            )
            val slowGate = CompletableDeferred<List<MediaFile>>()
            val fastGate = CompletableDeferred<List<MediaFile>>()
            var slowCancelled = false
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery {
                scanner.listDirectoryContents(slowPath, any(), any(), any(), any())
            } coAnswers {
                try {
                    slowGate.await()
                } catch (e: CancellationException) {
                    slowCancelled = true
                    throw e
                }
            }
            coEvery {
                scanner.listDirectoryContents(fastPath, any(), any(), any(), any())
            } coAnswers {
                fastGate.await()
            }
            val scannerFactory = mockk<MediaScannerFactory>()
            every { scannerFactory.getScanner(ResourceType.SFTP) } returns scanner

            val state = MutableStateFlow(
                BrowseState(
                    resource = resource,
                    isSubfolderMode = true,
                    currentPath = rootPath,
                )
            )
            var loading = false
            val manager = BrowseNavigationManager(
                context = context,
                scope = TestScope(dispatcherRule.testDispatcher),
                ioDispatcher = dispatcherRule.testDispatcher,
                stateFlow = state,
                updateState = { transform -> state.value = transform(state.value) },
                sendEvent = {},
                setLoading = { loading = it },
                mediaScannerFactory = scannerFactory,
                cancelLoad = {},
                onLoadMediaFiles = {},
                onLoadResource = {},
            )

            withPinnedPoolDispatchers(dispatcherRule.testDispatcher) {
                manager.navigateToFolder(dirItem("slow", slowPath))
                runCurrent()
                assertTrue(loading)

                manager.navigateToFolder(dirItem("fast", fastPath))
                runCurrent()
                assertTrue(slowCancelled)
                assertTrue(loading)

                val expected = listOf(fileItem("fast.jpg", "$fastPath/fast.jpg"))
                fastGate.complete(expected)
                advanceUntilIdle()

                assertEquals(fastPath, state.value.currentPath)
                assertEquals(expected, state.value.mediaFiles)
                assertEquals(1, state.value.totalFileCount)
                assertFalse(loading)
            }
        }

    @Test
    fun `late non-cancellable listing cannot overwrite newer folder`() =
        runTest(dispatcherRule.testDispatcher) {
            val rootPath = "sftp://host:22/LAB Evening"
            val slowPath = "$rootPath/slow"
            val fastPath = "$rootPath/fast"
            val resource = createMediaResource(
                name = "LAB Evening",
                path = rootPath,
                type = ResourceType.SFTP,
                scanSubdirectories = true,
                showSubfoldersAsItems = true,
            )
            val lateGate = CompletableDeferred<List<MediaFile>>()
            val fastFiles = listOf(fileItem("fresh.jpg", "$fastPath/fresh.jpg"))
            val staleFiles = listOf(
                fileItem("stale1.jpg", "$slowPath/stale1.jpg"),
                fileItem("stale2.jpg", "$slowPath/stale2.jpg"),
            )
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery {
                scanner.listDirectoryContents(slowPath, any(), any(), any(), any())
            } coAnswers {
                withContext(NonCancellable) { lateGate.await() }
            }
            coEvery {
                scanner.listDirectoryContents(fastPath, any(), any(), any(), any())
            } returns fastFiles
            val scannerFactory = mockk<MediaScannerFactory>()
            every { scannerFactory.getScanner(ResourceType.SFTP) } returns scanner

            val state = MutableStateFlow(
                BrowseState(resource = resource, isSubfolderMode = true, currentPath = rootPath)
            )
            var loading = false
            val manager = BrowseNavigationManager(
                context = context,
                scope = TestScope(dispatcherRule.testDispatcher),
                ioDispatcher = dispatcherRule.testDispatcher,
                stateFlow = state,
                updateState = { transform -> state.value = transform(state.value) },
                sendEvent = {},
                setLoading = { loading = it },
                mediaScannerFactory = scannerFactory,
                cancelLoad = {},
                onLoadMediaFiles = {},
                onLoadResource = {},
            )

            withPinnedPoolDispatchers(dispatcherRule.testDispatcher) {
                manager.navigateToFolder(dirItem("slow", slowPath))
                runCurrent()
                manager.navigateToFolder(dirItem("fast", fastPath))
                runCurrent()
                assertEquals(fastFiles, state.value.mediaFiles)
                assertEquals(1, state.value.totalFileCount)
                assertFalse(loading)

                lateGate.complete(staleFiles)
                advanceUntilIdle()
                assertEquals(fastPath, state.value.currentPath)
                assertEquals(fastFiles, state.value.mediaFiles)
                assertEquals(1, state.value.totalFileCount)
            }
        }

    @Test
    fun `cancelDirectoryLoad and resetToRoot cancel in-flight listing and ignore late results`() =
        runTest(dispatcherRule.testDispatcher) {
            val rootPath = "sftp://host:22/LAB Evening"
            val slowPath = "$rootPath/slow"
            val resource = createMediaResource(
                name = "LAB Evening",
                path = rootPath,
                type = ResourceType.SFTP,
                scanSubdirectories = true,
                showSubfoldersAsItems = true,
            )
            val staleFiles = listOf(
                fileItem("stale1.jpg", "$slowPath/stale1.jpg"),
                fileItem("stale2.jpg", "$slowPath/stale2.jpg"),
            )
            val scanner = mockk<MediaScanner>(relaxed = true)
            val scannerFactory = mockk<MediaScannerFactory>()
            every { scannerFactory.getScanner(ResourceType.SFTP) } returns scanner

            val state = MutableStateFlow(
                BrowseState(resource = resource, isSubfolderMode = true, currentPath = rootPath)
            )
            var loading = false
            var rootReloads = 0
            val manager = BrowseNavigationManager(
                context = context,
                scope = TestScope(dispatcherRule.testDispatcher),
                ioDispatcher = dispatcherRule.testDispatcher,
                stateFlow = state,
                updateState = { transform -> state.value = transform(state.value) },
                sendEvent = {},
                setLoading = { loading = it },
                mediaScannerFactory = scannerFactory,
                cancelLoad = {},
                onLoadMediaFiles = { rootReloads++ },
                onLoadResource = {},
            )

            withPinnedPoolDispatchers(dispatcherRule.testDispatcher) {
                val cancelGate = CompletableDeferred<List<MediaFile>>()
                coEvery {
                    scanner.listDirectoryContents(slowPath, any(), any(), any(), any())
                } coAnswers {
                    withContext(NonCancellable) { cancelGate.await() }
                }
                manager.navigateToFolder(slowPath)
                runCurrent()
                assertTrue(loading)

                manager.cancelDirectoryLoad()
                assertFalse(loading)
                cancelGate.complete(staleFiles)
                advanceUntilIdle()
                assertTrue(state.value.mediaFiles.isEmpty())
                assertNull(state.value.totalFileCount)

                val resetGate = CompletableDeferred<List<MediaFile>>()
                coEvery {
                    scanner.listDirectoryContents(slowPath, any(), any(), any(), any())
                } coAnswers {
                    withContext(NonCancellable) { resetGate.await() }
                }
                manager.navigateToFolder(slowPath)
                runCurrent()
                manager.resetToRoot()
                assertEquals(1, rootReloads)
                assertFalse(state.value.isSubfolderMode)
                resetGate.complete(staleFiles)
                advanceUntilIdle()
                assertTrue(state.value.mediaFiles.isEmpty())
                assertNull(state.value.totalFileCount)
            }
        }

    @Test
    fun `launchReload refreshes active subfolder when clearList is false and reloads root when clearList is true`() =
        runTest(dispatcherRule.testDispatcher) {
            val rootPath = "sftp://host:22/LAB Evening"
            val photosPath = "$rootPath/photos"
            val resource = createMediaResource(
                id = 7L,
                name = "LAB Evening",
                path = rootPath,
                type = ResourceType.SFTP,
                scanSubdirectories = true,
                showSubfoldersAsItems = true,
            )
            val state = MutableStateFlow(
                BrowseState(
                    resource = resource,
                    isSubfolderMode = true,
                    currentPath = photosPath,
                    pathStack = listOf(rootPath),
                    currentFolderName = "photos",
                )
            )
            var rootReloadCount = 0
            val reloadedSubfolders = mutableListOf<String>()
            val manager = BrowseRefreshManager(
                syncMediaStoreUseCase = mockk(relaxed = true),
                smbOperationsUseCase = mockk(relaxed = true),
                cachedFileListRepository = mockk(relaxed = true),
                mutationJournal = InMemoryMutationJournal(),
                resourceId = 7L,
                scope = TestScope(dispatcherRule.testDispatcher),
                ioDispatcher = dispatcherRule.testDispatcher,
                stateFlow = state,
                updateState = { transform -> state.value = transform(state.value) },
                setLastEmittedMediaFilesNull = {},
                setIgnoringFileChanges = {},
                loadResource = { rootReloadCount++ },
            ).apply {
                reloadCurrentSubfolder = { path -> reloadedSubfolders.add(path) }
            }

            manager.launchReload(clearList = false)
            advanceUntilIdle()
            assertEquals(listOf(photosPath), reloadedSubfolders)
            assertEquals(0, rootReloadCount)

            manager.launchReload(clearList = true)
            advanceUntilIdle()
            assertEquals(1, rootReloadCount)
        }

    @Test
    fun `reportFilterSuppressedFiles probes non-recursively in subfolder mode and loadResource resets`() =
        runTest(dispatcherRule.testDispatcher) {
            val rootPath = "sftp://host:22/LAB Evening"
            val resource = createMediaResource(
                id = 9L,
                name = "LAB Evening",
                path = rootPath,
                type = ResourceType.SFTP,
                scanSubdirectories = true,
                showSubfoldersAsItems = true,
            )
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery { scanner.getFileCount(rootPath, any(), any(), any(), false, any()) } returns 0
            coEvery { scanner.getFileCount(rootPath, any(), any(), any(), true, any()) } returns NESTED_FILE_COUNT
            val scannerFactory = mockk<MediaScannerFactory>()
            every { scannerFactory.getScanner(ResourceType.SFTP) } returns scanner

            val state = MutableStateFlow(
                BrowseState(
                    resource = resource,
                    isSubfolderMode = true,
                    currentPath = rootPath,
                    currentFolderName = "photos",
                    folderNameStack = listOf("old"),
                    filteredOutCount = STALE_FILTERED_COUNT,
                    typeGatedOutCount = 1,
                )
            )
            val settings = AppSettings(imageSizeMin = SIZE_MIN_BYTES)
            val resolveScanFilter = ResolveScanFilterUseCase(mockk<MediaCapabilities>(relaxed = true))
            val loadManager = createLoadManager(resource, rootPath, scannerFactory, state, settings, resolveScanFilter)

            val scanFilter = resolveScanFilter(resource, settings)
            loadManager.reportFilterSuppressedFiles(resource, scanFilter, unfilteredFileCount = 0)

            assertEquals(0, state.value.filteredOutCount)
            coVerify(exactly = 1) { scanner.getFileCount(rootPath, any(), any(), any(), false, any()) }
            coVerify(exactly = 0) { scanner.getFileCount(rootPath, any(), any(), any(), true, any()) }

            val subfolderPath = "$rootPath/photos"
            coEvery {
                scanner.getFileCount(subfolderPath, any(), any(), any(), false, any())
            } returns SIZE_REFUSED_COUNT
            state.value = state.value.copy(currentPath = subfolderPath)
            loadManager.reportFilterSuppressedFiles(resource, scanFilter, unfilteredFileCount = 0)
            assertEquals(SIZE_REFUSED_COUNT, state.value.filteredOutCount)
            assertFalse(state.value.filteredOutCount == 0)

            loadManager.loadResource()
            advanceUntilIdle()
            assertNull(state.value.currentFolderName)
            assertTrue(state.value.folderNameStack.isEmpty())
            assertEquals(0, state.value.filteredOutCount)
            assertEquals(0, state.value.typeGatedOutCount)
        }

    @Test
    fun `loadMediaFiles clears stale totalFileCount instead of reseeding prior resource fileCount`() =
        runTest(dispatcherRule.testDispatcher) {
            val rootPath = "sftp://host:22/PHOTO"
            val resource = createMediaResource(
                name = "PHOTO",
                path = rootPath,
                type = ResourceType.SFTP,
                fileCount = STALE_SUBFOLDER_COUNT,
                lastBrowseDate = SAMPLE_TIME_MS,
            )
            val state = MutableStateFlow(
                BrowseState(
                    resource = resource,
                    totalFileCount = STALE_SUBFOLDER_COUNT,
                    loadingProgress = 0,
                )
            )
            val loadManager = createLoadManager(
                resource = resource,
                rootPath = rootPath,
                scannerFactory = mockk(relaxed = true),
                state = state,
                settings = AppSettings(),
                resolveScanFilter = ResolveScanFilterUseCase(mockk<MediaCapabilities>(relaxed = true)),
            )

            loadManager.loadMediaFiles()
            advanceUntilIdle()

            assertNull(state.value.totalFileCount)
            val header = BrowseUtilityManager(context).buildResourceInfo(state.value)
            assertFalse(header.contains("$STALE_SUBFOLDER_COUNT"))
        }

    @Test
    fun `loadResource does not fabricate media-type filter for allFiles resource`() =
        runTest(dispatcherRule.testDispatcher) {
            val downloadsPath = "/storage/emulated/0/Download"
            val resource = createMediaResource(
                id = 9L,
                name = "Downloads",
                path = downloadsPath,
                type = ResourceType.LOCAL,
                allFiles = true,
                supportedMediaTypes = setOf(
                    MediaType.AUDIO,
                    MediaType.IMAGE,
                    MediaType.PDF,
                    MediaType.VIDEO,
                ),
            )
            val state = MutableStateFlow(BrowseState())
            val loadManager = createLoadManager(
                resource = resource,
                rootPath = downloadsPath,
                scannerFactory = mockk(relaxed = true),
                state = state,
                settings = AppSettings(),
                resolveScanFilter = ResolveScanFilterUseCase(mockk<MediaCapabilities>(relaxed = true)),
            )

            loadManager.loadResource()
            advanceUntilIdle()

            assertNull(state.value.filter)
        }

    @Test
    fun `buildResourceInfo shows filtered count and omits All Files when media-type filter is active`() {
        val utility = BrowseUtilityManager(context)
        // A picked folder tree: a raw local path is relabelled with the reachable types when the build
        // holds no all-files access.
        val resource = createMediaResource(
            name = "Downloads",
            path = "content://com.android.externalstorage.documents/tree/primary%3ADownload",
            type = ResourceType.LOCAL,
            allFiles = true,
            supportedMediaTypes = setOf(
                MediaType.AUDIO,
                MediaType.IMAGE,
                MediaType.PDF,
                MediaType.VIDEO,
            ),
        )
        val filteredState = BrowseState(
            resource = resource,
            totalFileCount = DOWNLOADS_TOTAL_COUNT,
            mediaFiles = emptyList(),
            filter = FileFilter(
                mediaTypes = setOf(
                    MediaType.AUDIO,
                    MediaType.IMAGE,
                    MediaType.PDF,
                    MediaType.VIDEO,
                ),
            ),
        )
        val unfilteredState = BrowseState(
            resource = resource,
            totalFileCount = DOWNLOADS_TOTAL_COUNT,
            mediaFiles = listOf(fileItem("a.apk", "/storage/emulated/0/Download/a.apk")),
            filter = null,
        )

        val filteredInfo = utility.buildResourceInfo(filteredState)
        val unfilteredInfo = utility.buildResourceInfo(unfilteredState)

        assertTrue(filteredInfo.contains("(0/$DOWNLOADS_TOTAL_COUNT)"))
        assertFalse(filteredInfo.contains("All Files"))
        assertTrue(unfilteredInfo.contains("($DOWNLOADS_TOTAL_COUNT files)"))
        assertTrue(unfilteredInfo.contains("All Files"))
    }

    @Suppress("LongParameterList")
    private fun createLoadManager(
        resource: MediaResource,
        rootPath: String,
        scannerFactory: MediaScannerFactory,
        state: MutableStateFlow<BrowseState>,
        settings: AppSettings,
        resolveScanFilter: ResolveScanFilterUseCase,
    ): BrowseResourceLoadManager {
        val getResourcesUseCase = mockk<GetResourcesUseCase>(relaxed = true)
        coEvery { getResourcesUseCase.getById(9L) } returns resource
        val gate = mockk<RemoteSourceAvailabilityGate>(relaxed = true)
        every { gate.isEnabled(any<MediaResource>()) } returns true
        every { gate.isEnabled(any<RemoteSourceId>()) } returns true
        val cacheManager = mockk<BrowseCacheManager>(relaxed = true)
        every { cacheManager.checkCache(any(), any(), any()) } returns
            BrowseCacheManager.CacheCheckResult.UseCache(listOf(dirItem("photos", "$rootPath/photos")))

        return BrowseResourceLoadManager(
            context = context,
            updateResourceUseCase = mockk(relaxed = true),
            cachedFileListRepository = mockk(relaxed = true),
            verifyCloudAccountAuthUseCase = mockk(relaxed = true),
            favoritesUseCase = mockk(relaxed = true),
            audioMetadataLoader = mockk(relaxed = true),
            cleanupOrphanedTempFilesUseCase = mockk(relaxed = true),
            getResourcesUseCase = getResourcesUseCase,
            remoteSourceGate = gate,
            resolveScanFilter = resolveScanFilter,
            mediaScannerFactory = scannerFactory,
            cacheManager = cacheManager,
            loadingManager = mockk(relaxed = true),
            scope = TestScope(dispatcherRule.testDispatcher),
            ioDispatcher = dispatcherRule.testDispatcher,
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            stateFlow = state,
            updateState = { transform -> state.value = transform(state.value) },
            sendEvent = {},
            setLoading = {},
            isLoading = { false },
            getSettings = { settings },
            resourceId = 9L,
            awaitSourceAccess = {},
            skipAvailabilityCheck = true,
            paginationThreshold = DEFAULT_PAGINATION,
            setLoadFilesJobRef = {},
            setLoadResourceJobRef = {},
            setStopButtonTimerJobRef = {},
            shouldStopScanRef = AtomicBoolean(false),
            loadFavorites = {},
            onFilesLoadedSaveAndEnrich = { _, _ -> },
            onHandleLoadingError = { _, _ -> },
            schedulePlayerWarmup = {},
            filterForDisplay = { it },
            updateResourceMetadata = { _, _, _ -> },
            startFileObserver = {},
            sortFiles = { files, _, _ -> files },
        )
    }

    private fun dirItem(name: String, path: String) = MediaFile(
        name = name,
        path = path,
        size = 0L,
        createdDate = 0L,
        type = MediaType.IMAGE,
        isDirectory = true,
    )

    private fun fileItem(name: String, path: String) = MediaFile(
        name = name,
        path = path,
        size = SAMPLE_FILE_BYTES,
        createdDate = SAMPLE_TIME_MS,
        type = MediaType.IMAGE,
        isDirectory = false,
    )

    private companion object {
        const val SUBFOLDER_ROOT_COUNT = 4
        const val SUBFOLDER_PHOTOS_COUNT = 12
        const val STALE_SUBFOLDER_COUNT = 35
        const val STALE_FILTERED_COUNT = 51
        const val NESTED_FILE_COUNT = 51
        const val SIZE_REFUSED_COUNT = 3
        const val SIZE_MIN_BYTES = 10_000L
        const val DEFAULT_PAGINATION = 500
        const val SAMPLE_FILE_BYTES = 2048L
        const val SAMPLE_TIME_MS = 1_000L
        const val DOWNLOADS_TOTAL_COUNT = 8
    }
}
