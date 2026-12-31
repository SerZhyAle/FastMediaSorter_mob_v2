package com.sza.fastmediasorter.ui.streams

import com.sza.fastmediasorter.data.repository.settings.StreamsSessionStore
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveLiveBroadcastSourcesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.HideStreamSourceUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObserveHiddenStreamSourcesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamCollectionsUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamPlayOutcomesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamSourcesUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * S1154: the reversible VIDEO-filter -> GRID auto-switch in [StreamsViewModel]. Entering the VIDEO
 * filter remembers the current mode and forces GRID; leaving restores it; a deliberate in-filter toggle
 * updates the restore baseline; the auto mode is never persisted as the default.
 * S3881: typing a search query writes nothing and never pre-empts the async session restore.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamsViewModelAutoGridTest {

    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    private fun viewModel(sessionStore: StreamsSessionStore = mockk(relaxed = true)): StreamsViewModel {
        val observeStreamSources = mockk<ObserveStreamSourcesUseCase>()
        every { observeStreamSources() } returns flowOf(emptyList())
        val settingsRepository = mockk<SettingsRepository>()
        every { settingsRepository.getSettings() } returns flowOf(AppSettings())
        val favoritesUseCase = mockk<FavoritesUseCase>(relaxed = true)
        every { favoritesUseCase.observeFavoriteStreamIdentities() } returns flowOf(emptySet())
        val observeStreamPlayOutcomes = mockk<ObserveStreamPlayOutcomesUseCase>()
        every { observeStreamPlayOutcomes() } returns flowOf(emptyMap())
        // S2669: the collections Flow is one of the combine's inputs - a relaxed mock would answer null
        // and the pipeline would never emit, so this grid-focused test declares an empty delivery.
        val observeStreamCollections = mockk<ObserveStreamCollectionsUseCase>()
        every { observeStreamCollections() } returns flowOf(emptyList())
        val observeLiveBroadcastSources = mockk<ObserveLiveBroadcastSourcesUseCase>()
        every { observeLiveBroadcastSources(any()) } returns flowOf(emptyList())
        val observeHiddenStreamSources = mockk<ObserveHiddenStreamSourcesUseCase>()
        every { observeHiddenStreamSources() } returns flowOf(emptyList())
        return StreamsViewModel(
            observeStreamSources = observeStreamSources,
            addStreamSource = mockk(relaxed = true),
            updateStreamSource = mockk(relaxed = true),
            importStreamPlaylist = mockk(relaxed = true),
            importStreamCatalog = mockk(relaxed = true),
            importStreamBroadcast = mockk(relaxed = true),
            pinStreamSource = mockk(relaxed = true),
            unpinStreamSource = mockk(relaxed = true),
            reorderPinnedStream = mockk(relaxed = true),
            removeStreamSource = mockk(relaxed = true),
            recordStreamPlayOutcome = mockk(relaxed = true),
            observeStreamPlayOutcomes = observeStreamPlayOutcomes,
            getStreamSourceByUrl = mockk(relaxed = true),
            favoritesUseCase = favoritesUseCase,
            settingsRepository = settingsRepository,
            sessionStore = sessionStore,
            networkContextAnalyzer = mockk(relaxed = true),
            streamFramePersistentStore = mockk(relaxed = true),
            streamTrackPreferenceUseCase = mockk(relaxed = true),
            streamResumeStateRepository = mockk(relaxed = true),
            applicationScope = CoroutineScope(dispatcherRule.testDispatcher),
            topicLabelProvider = mockk(relaxed = true),
            // S1502: the catalog pass now runs on an injected dispatcher. Handing it the rule's test
            // dispatcher keeps the emission synchronous, so the assertions below still observe the
            // state without waiting on a real background thread.
            defaultDispatcher = dispatcherRule.testDispatcher,
            clearDownloadedStreams = mockk(relaxed = true),
            // S1799: wear-send gate and use case are inert in this grid-focused test.
            mediaCapabilities = mockk(relaxed = true),
            sendStreamToWatchUseCase = mockk(relaxed = true),
            buildWatchBroadcastHandoff = mockk(relaxed = true),
            observeStreamCollections = observeStreamCollections,
            observeLiveBroadcastSources = observeLiveBroadcastSources,
            resolveStreamCatalogOffer = mockk(relaxed = true),
            watchBroadcastStartUseCase = mockk(relaxed = true),
            artworkManifest = mockk(relaxed = true),
            hideStreamSource = mockk<HideStreamSourceUseCase>(relaxed = true),
            observeHiddenStreamSources = observeHiddenStreamSources,
            synchronizeFavoritesAndPinnedStreams = mockk(relaxed = true),
            streamMarksSyncManager = mockk(relaxed = true),
        )
    }

    private val video = StreamsViewModel.MediaKindFilter.VIDEO
    private val all = StreamsViewModel.MediaKindFilter.ALL

    @Test
    fun `filter to VIDEO while in LIST switches to GRID`() = runTest(dispatcherRule.testDispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        assertEquals(DisplayMode.LIST, vm.state.value.displayMode)

        vm.onFilter(mediaKind = video)
        advanceUntilIdle()

        assertEquals(DisplayMode.GRID, vm.state.value.displayMode)
    }

    @Test
    fun `leaving VIDEO restores the pre-video LIST mode`() = runTest(dispatcherRule.testDispatcher) {
        val vm = viewModel()
        advanceUntilIdle()

        vm.onFilter(mediaKind = video)
        advanceUntilIdle()
        vm.onFilter(mediaKind = all)
        advanceUntilIdle()

        assertEquals(DisplayMode.LIST, vm.state.value.displayMode)
    }

    @Test
    fun `a manual LIST toggle while VIDEO is active survives leaving the filter`() =
        runTest(dispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            vm.onFilter(mediaKind = video)
            advanceUntilIdle()
            assertEquals(DisplayMode.GRID, vm.state.value.displayMode)

            vm.onToggleDisplayMode() // GRID -> LIST while VIDEO active updates the restore baseline
            advanceUntilIdle()
            assertEquals(DisplayMode.LIST, vm.state.value.displayMode)

            vm.onFilter(mediaKind = all)
            advanceUntilIdle()
            assertEquals(DisplayMode.LIST, vm.state.value.displayMode)
        }

    @Test
    fun `entering VIDEO while already GRID leaves GRID and restores GRID on leaving`() =
        runTest(dispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            vm.onToggleDisplayMode() // LIST -> GRID while filter is ALL (baseline untouched)
            advanceUntilIdle()
            assertEquals(DisplayMode.GRID, vm.state.value.displayMode)

            vm.onFilter(mediaKind = video)
            advanceUntilIdle()
            assertEquals(DisplayMode.GRID, vm.state.value.displayMode)

            vm.onFilter(mediaKind = all)
            advanceUntilIdle()
            assertEquals(DisplayMode.GRID, vm.state.value.displayMode)
        }

    @Test
    fun `typing before the session read completes keeps the restored filter and writes nothing`() =
        runTest(dispatcherRule.testDispatcher) {
            val readGate = CompletableDeferred<Unit>()
            val saved = StreamsSessionStore.Session(
                lastSort = StreamsViewModel.SortMode.COUNTRY.name,
                lastMediaFilter = StreamsViewModel.MediaKindFilter.AUDIO.name,
                lastCategory = "news",
                lastTopic = null,
                lastLanguage = null,
                lastCountry = null,
                lastPinnedOnly = true,
                lastCatalogRefreshAt = 0L,
                lastDisplayMode = null,
                lastScrollPosition = null,
            )
            val sessionStore = mockk<StreamsSessionStore>(relaxed = true)
            coEvery { sessionStore.read() } coAnswers {
                readGate.await()
                saved
            }
            val vm = viewModel(sessionStore)
            advanceUntilIdle()

            vm.onQueryChanged("b")
            vm.onQueryChanged("bb")
            vm.onQueryChanged("bbc")
            advanceUntilIdle()
            readGate.complete(Unit)
            advanceUntilIdle()

            val filter = vm.state.value.filter
            assertEquals(StreamsViewModel.SortMode.COUNTRY, filter.sort)
            assertEquals(StreamsViewModel.MediaKindFilter.AUDIO, filter.mediaKind)
            assertEquals("news", filter.category)
            assertEquals(true, filter.pinnedOnly)
            assertEquals("bbc", filter.query)
            coVerify(exactly = 0) {
                sessionStore.writeFilterState(any(), any(), any(), any(), any(), any(), any())
            }
        }
}
