package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.core.capability.RemoteSourceId
import com.sza.fastmediasorter.data.local.preferences.BrowseStateDataStore
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.ResolveScanFilterUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.loading.BrowseLoadingManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
class BrowsePhantomFilterBugfixTest {

    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `loadMediaFiles persists original resource supportedMediaTypes instead of scan-expanded types`() =
        runTest(dispatcherRule.testDispatcher) {
            val sharePath = "sftp://host:22/share"
            val defaultTypes = setOf(
                MediaType.IMAGE,
                MediaType.VIDEO,
                MediaType.AUDIO,
                MediaType.GIF,
            )
            val resource = createMediaResource(
                id = RESOURCE_ID,
                name = "PC Share",
                path = sharePath,
                type = ResourceType.SFTP,
                allFiles = true,
                supportedMediaTypes = defaultTypes,
            )
            val state = MutableStateFlow(BrowseState(resource = resource))
            var persistedResource: MediaResource? = null
            var scannedTypes: Set<MediaType>? = null
            val loadingManager = mockk<BrowseLoadingManager>()
            coEvery { loadingManager.loadFilesStandard(any(), any()) } coAnswers {
                val request = firstArg<BrowseLoadingManager.StandardScanRequest>()
                val callbacks = secondArg<BrowseLoadingManager.LoadingCallbacks>()
                scannedTypes = request.resource.supportedMediaTypes
                callbacks.updateResourceMetadata(request.resource, SAMPLE_FILE_COUNT, 0)
            }
            val capabilities = mockk<MediaCapabilities>(relaxed = true)
            every { capabilities.supportsImages } returns true
            every { capabilities.supportsVideo } returns true
            every { capabilities.supportsAudio } returns true
            every { capabilities.supportsDocuments } returns true
            every { capabilities.supportsEpub } returns true

            val loadManager = createLoadManager(
                resource = resource,
                state = state,
                loadingManager = loadingManager,
                capabilities = capabilities,
                onPersistMetadata = { res -> persistedResource = res },
            )

            loadManager.loadMediaFiles()
            advanceUntilIdle()

            assertTrue((scannedTypes?.size ?: 0) > defaultTypes.size)
            assertEquals(defaultTypes, persistedResource?.supportedMediaTypes)
        }

    private fun createLoadManager(
        resource: MediaResource,
        state: MutableStateFlow<BrowseState>,
        loadingManager: BrowseLoadingManager,
        capabilities: MediaCapabilities,
        onPersistMetadata: (MediaResource) -> Unit,
    ): BrowseResourceLoadManager {
        val getResourcesUseCase = mockk<GetResourcesUseCase>(relaxed = true)
        coEvery { getResourcesUseCase.getById(RESOURCE_ID) } returns resource
        val gate = mockk<RemoteSourceAvailabilityGate>(relaxed = true)
        every { gate.isEnabled(any<MediaResource>()) } returns true
        every { gate.isEnabled(any<RemoteSourceId>()) } returns true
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
            resolveScanFilter = ResolveScanFilterUseCase(capabilities),
            mediaScannerFactory = mockk(relaxed = true),
            cacheManager = mockk(relaxed = true),
            loadingManager = loadingManager,
            scope = TestScope(dispatcherRule.testDispatcher),
            ioDispatcher = dispatcherRule.testDispatcher,
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            stateFlow = state,
            updateState = { transform -> state.value = transform(state.value) },
            sendEvent = {},
            setLoading = {},
            isLoading = { false },
            getSettings = { AppSettings() },
            resourceId = RESOURCE_ID,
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
            updateResourceMetadata = { res, _, _ -> onPersistMetadata(res) },
            startFileObserver = {},
            sortFiles = { files, _, _ -> files },
        )
    }

    @Test
    fun `checkAndReloadIfResourceChanged detects allFiles toggle and clears non-user default filter`() =
        runTest(dispatcherRule.testDispatcher) {
            val defaultTypes = setOf(
                MediaType.IMAGE,
                MediaType.VIDEO,
                MediaType.AUDIO,
                MediaType.GIF,
            )
            val beforeEdit = createMediaResource(
                id = RESOURCE_ID,
                name = "Share",
                path = "sftp://host:22/share",
                type = ResourceType.SFTP,
                allFiles = false,
                supportedMediaTypes = defaultTypes,
            )
            val afterEdit = beforeEdit.copy(allFiles = true)
            val getResourcesUseCase = mockk<GetResourcesUseCase>()
            coEvery { getResourcesUseCase.getById(RESOURCE_ID) } returns afterEdit
            val state = MutableStateFlow(
                BrowseState(
                    resource = beforeEdit,
                    filter = FileFilter(mediaTypes = defaultTypes),
                )
            )
            var reloadCalled = false
            val syncManager = BrowseStateSyncManager(
                useCases = BrowseStateSyncUseCases(
                    favoritesUseCase = mockk(relaxed = true),
                    materializeFavoritesUseCase = mockk(relaxed = true),
                    getResourcesUseCase = getResourcesUseCase,
                ),
                resourceId = RESOURCE_ID,
                scope = TestScope(dispatcherRule.testDispatcher),
                ioDispatcher = dispatcherRule.testDispatcher,
                stateFlow = state,
                updateState = { transform -> state.value = transform(state.value) },
                setLoading = {},
                scheduleWarmupIfEligible = {},
                reloadFiles = { reloadCalled = it },
            )

            syncManager.checkAndReloadIfResourceChanged()
            advanceUntilIdle()

            assertTrue(reloadCalled)
            assertEquals(afterEdit, state.value.resource)
            assertNull(state.value.filter)
        }

    @Test
    fun `onShutdown clears persisted filter when state holds only resource default filter`() =
        runTest(dispatcherRule.testDispatcher) {
            val defaultTypes = setOf(
                MediaType.IMAGE,
                MediaType.VIDEO,
                MediaType.AUDIO,
                MediaType.GIF,
            )
            val resource = createMediaResource(
                id = RESOURCE_ID,
                name = "Local",
                path = "/storage/emulated/0/Pictures",
                type = ResourceType.LOCAL,
                allFiles = false,
                supportedMediaTypes = defaultTypes,
            )
            val dataStore = mockk<BrowseStateDataStore>(relaxed = true)
            val state = MutableStateFlow(
                BrowseState(
                    resource = resource,
                    filter = FileFilter(mediaTypes = defaultTypes),
                )
            )
            val coordinator = BrowseShutdownCoordinator(
                stateFlow = state,
                ioDispatcher = dispatcherRule.testDispatcher,
                browseStateDataStore = dataStore,
                hasActiveTransfer = { false },
                cleanupTrash = {},
                resourceId = RESOURCE_ID,
            )

            coordinator.onShutdown(TestScope(dispatcherRule.testDispatcher))
            advanceUntilIdle()
            coVerify(exactly = 1) { dataStore.saveFilter(RESOURCE_ID, null) }

            val userFilter = FileFilter(mediaTypes = setOf(MediaType.IMAGE))
            state.value = state.value.copy(filter = userFilter)
            coordinator.onShutdown(TestScope(dispatcherRule.testDispatcher))
            advanceUntilIdle()
            coVerify(exactly = 1) { dataStore.saveFilter(RESOURCE_ID, userFilter) }
        }

    private companion object {
        const val RESOURCE_ID = 9L
        const val SAMPLE_FILE_COUNT = 3
        const val DEFAULT_PAGINATION = 500
    }
}
