package com.sza.fastmediasorter.ui.tourist

import androidx.lifecycle.SavedStateHandle
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.model.tourist.SaveSpotResult
import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.model.tourist.TouristCounterState
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig
import com.sza.fastmediasorter.domain.model.tourist.TouristTileLayoutResolver
import com.sza.fastmediasorter.domain.model.tourist.TouristTilePreset
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import com.sza.fastmediasorter.domain.model.tourist.WatchHealthStats
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.TouristSavedSpotsRepository
import com.sza.fastmediasorter.domain.repository.TouristSpotSyncPublisher
import com.sza.fastmediasorter.domain.repository.TouristTileConfigRepository
import com.sza.fastmediasorter.domain.usecase.ToggleUnitSystemUseCase
import com.sza.fastmediasorter.domain.usecase.sensors.ObserveDeviceAttitudeUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.EditTouristSpotsUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.ObserveTouristCounterUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.ObserveTouristDashboardUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.ObserveTouristTileConfigUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.ObserveTouristWaypointUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.ObserveWatchTouristHealthUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.SaveTouristHikeUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.SaveTouristSpotUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * S3011: verifies that the Tourist dashboard ViewModel respects stepsAvailable from state.
 * S4145: the dashboard flow runs only while the state has a collector.
 * S4150: a watch tile is accepted only when the build offers watch health.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TouristInfoViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher())

    private val flow = MutableStateFlow(TouristDashboardState(stepsAvailable = false))
    private val observeTouristDashboardUseCase = mockk<ObserveTouristDashboardUseCase>(relaxed = true).also {
        every { it(any()) } returns flow
    }
    private val watchFlow = MutableStateFlow(WatchHealthStats())
    private val observeWatchHealth = mockk<ObserveWatchTouristHealthUseCase>().also {
        every { it() } returns watchFlow
    }
    private val observeCounter = mockk<ObserveTouristCounterUseCase>().also {
        every { it() } returns MutableStateFlow(TouristCounterState())
    }

    private val spotsRepository = FakeSavedSpotsRepository()
    private val tileConfigRepository = FakeTileConfigRepository()
    private var storedSettings = AppSettings(unitSystem = UnitSystem.METRIC)
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true).also { repo ->
        coEvery { repo.updateSettings(any<suspend (AppSettings) -> AppSettings>()) } coAnswers {
            val transform = firstArg<suspend (AppSettings) -> AppSettings>()
            storedSettings = transform(storedSettings)
        }
    }
    private val spotPublisher = object : TouristSpotSyncPublisher {
        override suspend fun publish(snapshot: SavedSpotsSnapshot) = Unit
    }

    private fun newViewModel() =
        TouristInfoViewModel(
            TouristDashboardFeeds(
                observeTouristDashboardUseCase,
                observeWatchHealth,
                observeCounter,
                mockk<ObserveDeviceAttitudeUseCase>(relaxed = true),
                ObserveTouristTileConfigUseCase(tileConfigRepository),
            ),
            SavedStateHandle(),
            SaveTouristSpotUseCase(spotsRepository, spotPublisher),
            EditTouristSpotsUseCase(spotsRepository, spotPublisher),
            ObserveTouristWaypointUseCase(spotsRepository),
            mockk<SaveTouristHikeUseCase>(relaxed = true),
            ToggleUnitSystemUseCase(settingsRepository),
        )

    @Test
    fun `toggleUnitSystem flips between METRIC and IMPERIAL`() = runTest {
        storedSettings = AppSettings(unitSystem = UnitSystem.METRIC)
        val viewModel = newViewModel()

        viewModel.toggleUnitSystem()
        assertEquals(UnitSystem.IMPERIAL, storedSettings.unitSystem)

        viewModel.toggleUnitSystem()
        assertEquals(UnitSystem.METRIC, storedSettings.unitSystem)
    }

    @Test
    fun `selectTile WATCH_HEART_RATE ignored when the build does not offer watch health`() = runTest {
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }

        viewModel.selectTile(TouristTileType.WATCH_HEART_RATE)

        assertEquals(TouristTileType.SPEED, viewModel.state.value.focusedTile)
    }

    @Test
    fun `selectTile WATCH_HEART_RATE accepted when watch health is offered`() = runTest {
        watchFlow.value = WatchHealthStats(offered = true)
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }

        viewModel.selectTile(TouristTileType.WATCH_HEART_RATE)

        assertEquals(TouristTileType.WATCH_HEART_RATE, viewModel.state.value.focusedTile)
    }

    @Test
    fun `selectTile STEPS ignored when stepsAvailable is false`() = runTest {
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }

        viewModel.selectTile(TouristTileType.STEPS)

        assertEquals(TouristTileType.SPEED, viewModel.state.value.focusedTile)
    }

    @Test
    fun `selectTile STEPS accepted when stepsAvailable is true`() = runTest {
        flow.value = TouristDashboardState(stepsAvailable = true)
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }

        viewModel.selectTile(TouristTileType.STEPS)

        assertEquals(TouristTileType.STEPS, viewModel.state.value.focusedTile)
    }

    @Test
    fun `selectTile ALTITUDE accepted unconditionally`() = runTest {
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }

        viewModel.selectTile(TouristTileType.ALTITUDE)

        assertEquals(TouristTileType.ALTITUDE, viewModel.state.value.focusedTile)
    }

    @Test
    fun `selectTile PRESSURE ignored without a barometer`() = runTest {
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }

        viewModel.selectTile(TouristTileType.PRESSURE)

        assertEquals(TouristTileType.SPEED, viewModel.state.value.focusedTile)
    }

    @Test
    fun `selectTile STOPWATCH accepted unconditionally`() = runTest {
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }

        viewModel.selectTile(TouristTileType.STOPWATCH)

        assertEquals(TouristTileType.STOPWATCH, viewModel.state.value.focusedTile)
    }

    @Test
    fun `changing location precision restarts dashboard even when location remains granted`() = runTest {
        flow.value = TouristDashboardState(hasLocationPermission = true, hasActivityRecognitionPermission = false)
        var fineGranted = false
        every { observeTouristDashboardUseCase.hasLocationPermission() } returns true
        every { observeTouristDashboardUseCase.isLocationEnabled() } returns true
        every { observeTouristDashboardUseCase.hasFineLocationPermission() } answers { fineGranted }
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }
        viewModel.refreshPermissions()
        clearMocks(observeTouristDashboardUseCase, answers = false, recordedCalls = true)

        fineGranted = true
        viewModel.refreshPermissions()

        verify(exactly = 1) { observeTouristDashboardUseCase(any()) }
    }

    @Test
    fun `toggling system location restarts dashboard on resume refresh`() = runTest {
        flow.value = TouristDashboardState(
            hasLocationPermission = true,
            isLocationEnabled = false,
            hasActivityRecognitionPermission = true,
        )
        var locationEnabled = false
        every { observeTouristDashboardUseCase.hasLocationPermission() } returns true
        every { observeTouristDashboardUseCase.hasFineLocationPermission() } returns true
        every { observeTouristDashboardUseCase.hasActivityRecognitionPermission() } returns true
        every { observeTouristDashboardUseCase.isLocationEnabled() } answers { locationEnabled }
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }
        viewModel.refreshPermissions()
        clearMocks(observeTouristDashboardUseCase, answers = false, recordedCalls = true)

        locationEnabled = true
        viewModel.refreshPermissions()

        verify(exactly = 1) { observeTouristDashboardUseCase(any()) }
    }

    @Test
    fun `hiding the screen releases the dashboard flow without waiting for the stop timeout`() = runTest {
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }
        assertEquals(1, flow.subscriptionCount.value)

        viewModel.onScreenHidden()
        assertEquals(0, flow.subscriptionCount.value)

        viewModel.onScreenShown()
        assertEquals(1, flow.subscriptionCount.value)
    }

    @Test
    fun `dashboard flow is not subscribed without a collector`() {
        newViewModel()

        verify(exactly = 0) { observeTouristDashboardUseCase(any()) }
    }

    @Test
    fun `saveSpot without a fix emits NoFix`() = runTest {
        flow.value = TouristDashboardState(hasLocationPermission = true)
        every { observeTouristDashboardUseCase.hasFineLocationPermission() } returns true
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }

        viewModel.saveSpot("Car")

        assertEquals(SaveSpotResult.NoFix, viewModel.spotEvents.first())
    }

    @Test
    fun `hiding focused tile moves focus to first remaining visible tile`() = runTest {
        val viewModel = newViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect {} }

        viewModel.selectTile(TouristTileType.ALTITUDE)
        assertEquals(TouristTileType.ALTITUDE, viewModel.state.value.focusedTile)

        tileConfigRepository.setConfig(
            TouristTileLayoutResolver.applyPreset(
                TouristTilePreset.NAVIGATION_SENSORS,
                syncToWatch = true,
                nowMillis = 1L,
            ),
        )

        assertEquals(TouristTileType.COMPASS, viewModel.state.value.focusedTile)
    }

    /** FMSAND-5668: in-memory tile config store for ViewModel layout tests. */
    private class FakeTileConfigRepository : TouristTileConfigRepository {
        private val state = MutableStateFlow(TouristTileConfig())
        override val config: StateFlow<TouristTileConfig> = state

        override suspend fun ensureLoaded() = Unit

        override suspend fun update(
            transform: (TouristTileConfig) -> TouristTileConfig,
        ): TouristTileConfig {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }

        fun setConfig(config: TouristTileConfig) {
            state.value = config
        }
    }

    /** FMSAND-5665: in-memory store, so the real save and waypoint use cases run against it. */
    private class FakeSavedSpotsRepository : TouristSavedSpotsRepository {
        private val state = MutableStateFlow(SavedSpotsSnapshot())
        override val snapshot: StateFlow<SavedSpotsSnapshot> = state

        override suspend fun ensureLoaded() = Unit

        override suspend fun upsert(spot: SavedSpot) {
            state.value = state.value.copy(spots = state.value.spots.filterNot { it.id == spot.id } + spot)
        }

        override suspend fun replaceSpots(spots: List<SavedSpot>) {
            state.value = state.value.copy(spots = spots)
        }

        override suspend fun setActive(id: String?) {
            state.value = state.value.copy(activeId = id)
        }
    }
}
