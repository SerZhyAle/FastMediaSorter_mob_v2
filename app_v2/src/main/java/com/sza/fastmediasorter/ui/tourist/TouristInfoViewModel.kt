package com.sza.fastmediasorter.ui.tourist

import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.domain.model.sensors.AttitudeReading
import com.sza.fastmediasorter.domain.model.tourist.SaveSpotResult
import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.model.tourist.TouristHikeSource
import com.sza.fastmediasorter.domain.model.tourist.TouristTileLayoutResolver
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import com.sza.fastmediasorter.domain.model.tourist.isOffered
import com.sza.fastmediasorter.domain.tourist.TouristHikeRules
import com.sza.fastmediasorter.domain.usecase.ToggleUnitSystemUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.EditTouristSpotsUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.ObserveTouristWaypointUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.SaveTouristHikeUseCase
import com.sza.fastmediasorter.domain.usecase.tourist.SaveTouristSpotUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * S2922/S2995/S3011: ViewModel for the Tourist dashboard, managing live sensor telemetry and the hero focus tile.
 *
 * S4145: the dashboard flow is subscribed only while the screen collects [state]. Launching it in `init`
 * kept every sensor, the position listener and the weather loop alive for as long as the ViewModel - that
 * is, while the screen sat stopped in the back stack - and each new sensor multiplied that cost.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
class TouristInfoViewModel @Inject constructor(
    private val feeds: TouristDashboardFeeds,
    private val savedStateHandle: SavedStateHandle,
    private val saveTouristSpotUseCase: SaveTouristSpotUseCase,
    private val editTouristSpotsUseCase: EditTouristSpotsUseCase,
    private val observeTouristWaypointUseCase: ObserveTouristWaypointUseCase,
    private val saveTouristHikeUseCase: SaveTouristHikeUseCase,
    private val toggleUnitSystemUseCase: ToggleUnitSystemUseCase,
) : ViewModel() {

    /** FMSAND-5666: what a tap on "Reset trip" asks the screen to show. */
    sealed interface TripResetEvent {
        data object TripEmpty : TripResetEvent
        data class Confirm(val preview: TouristHike) : TripResetEvent
        data object Saved : TripResetEvent
        data object SaveFailed : TripResetEvent
    }

    private val tripResetChannel = Channel<TripResetEvent>(Channel.BUFFERED)

    val tripResetEvents: Flow<TripResetEvent> = tripResetChannel.receiveAsFlow()

    private val spotEventChannel = Channel<SaveSpotResult>(Channel.BUFFERED)

    /** FMSAND-5665: one-shot outcomes of a save, for the screen's message. */
    val spotEvents: Flow<SaveSpotResult> = spotEventChannel.receiveAsFlow()

    /** FMSAND-5665: the saved spots for the list; the repository loads itself on the first use case call. */
    val savedSpots: StateFlow<SavedSpotsSnapshot> = editTouristSpotsUseCase.snapshot

    private val focus = MutableStateFlow(
        savedStateHandle.get<String>(KEY_FOCUSED_TILE)
            ?.let { runCatching { TouristTileType.valueOf(it) }.getOrNull() }
            ?: TouristTileType.SPEED,
    )

    /** Bumped when a grant changed: the flow reads grants and binds listeners only when subscribed. */
    private val restartToken = MutableStateFlow(0)
    private var lastFineLocationPermission: Boolean? = null

    /** True from a real stop until the next start; a rotation never sets it, so it keeps the stop grace. */
    private val screenHidden = MutableStateFlow(false)

    private val sensorState = MutableStateFlow(TouristDashboardState(focusedTile = focus.value))

    /**
     * S4202: the primitive single-player stopwatch of the STOPWATCH tile. [stopwatchAccumulatedMillis] is
     * the frozen value at the last stop or start; while running the reading adds the monotonic distance
     * from [stopwatchStartMark], so a rotation or a process death recomputes the same elapsed span from
     * `SavedStateHandle` instead of restarting from zero.
     */
    private var stopwatchAccumulatedMillis = savedStateHandle.get<Long>(KEY_STOPWATCH_ELAPSED) ?: 0L
    private var stopwatchStartMark = savedStateHandle.get<Long>(KEY_STOPWATCH_MARK) ?: 0L
    private val stopwatchRunning = MutableStateFlow(savedStateHandle.get<Boolean>(KEY_STOPWATCH_RUNNING) ?: false)
    private val stopwatchElapsed = MutableStateFlow(
        if (stopwatchRunning.value) currentElapsed() else stopwatchAccumulatedMillis,
    )
    private var stopwatchTicker: Job? = null

    init {
        if (stopwatchRunning.value) startStopwatchTicker()
    }

    /**
     * S4560: the GYROSCOPE tile's attitude at sensor rate. Keyed on the focused tile and shared with no stop
     * timeout, so the rotation sensor and the gyroscope are registered only while that tile is focused and
     * the screen collects; any other focus emits null, which also rests the box.
     */
    val attitude: StateFlow<AttitudeReading?> = focus
        .map { it == TouristTileType.GYROSCOPE }
        .distinctUntilChanged()
        .flatMapLatest { focused -> if (focused) feeds.attitude() else flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)

    /** The turning speed reaches the dashboard state sampled, so the card and grid are not rebound at 50 Hz. */
    private val turnRate: Flow<Float?> = attitude
        .sample(TURN_RATE_SAMPLE_MS)
        .map { it?.turnRateDegreesPerSecond }
        .onStart { emit(null) }
        .distinctUntilChanged()

    val state: StateFlow<TouristDashboardState> = restartToken
        .combine(screenHidden) { token, hidden -> token to hidden }
        .flatMapLatest { (_, hidden) -> if (hidden) emptyFlow() else feeds.dashboard(focus.value) }
        // Merged before sensorState: selectTile judges a tap against it, and a watch tile is offered only here.
        .combine(feeds.watchHealth()) { sensor, watch -> sensor.copy(watch = watch) }
        .combine(feeds.counter().map { it.value }.distinctUntilChanged()) { sensor, count ->
            sensor.copy(counterValue = count)
        }
        .combine(stopwatchElapsed) { sensor, elapsed -> sensor.copy(stopwatchElapsedMillis = elapsed) }
        .combine(stopwatchRunning) { sensor, running -> sensor.copy(stopwatchRunning = running) }
        .combine(turnRate) { sensor, rate -> sensor.copy(turnRateDegreesPerSecond = rate) }
        .let { observeTouristWaypointUseCase(it) }
        .onEach { sensorState.value = it }
        .combine(feeds.tileConfig()) { sensor, config -> sensor to config }
        .combine(focus) { (sensor, config), focused ->
            val offered = TouristTileType.entries.filter { it.isOffered(sensor) }
            val visible = TouristTileLayoutResolver.visibleOffered(config, offered)
            val hiddenCount = TouristTileLayoutResolver.hiddenOfferedCount(config, offered)
            val effectiveFocused = TouristTileLayoutResolver.effectiveFocus(focused, config, offered)
            sensor.copy(
                focusedTile = effectiveFocused,
                visibleTiles = visible,
                hiddenTilesCount = hiddenCount,
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), sensorState.value)

    fun onScreenShown() {
        screenHidden.value = false
    }

    /**
     * Releases the position and sensor listeners at once instead of after the [state] stop timeout: the
     * app must not hold a location request once the user has left the screen.
     */
    fun onScreenHidden() {
        screenHidden.value = true
    }

    fun refreshPermissions() {
        val current = sensorState.value
        val fineLocationPermission = feeds.dashboard.hasFineLocationPermission()
        val precisionChanged = lastFineLocationPermission?.let { it != fineLocationPermission } == true
        lastFineLocationPermission = fineLocationPermission
        val locationChanged =
            feeds.dashboard.hasLocationPermission() != current.hasLocationPermission
        val locationEnabledChanged =
            feeds.dashboard.isLocationEnabled() != current.isLocationEnabled
        val activityChanged =
            feeds.dashboard.hasActivityRecognitionPermission() !=
                current.hasActivityRecognitionPermission
        val locationStateChanged =
            locationChanged || locationEnabledChanged || precisionChanged
        if (locationStateChanged || activityChanged) {
            restartToken.update { it + 1 }
        }
    }

    fun selectTile(tileType: TouristTileType) {
        if (!tileType.isOffered(sensorState.value) || tileType !in state.value.visibleTiles) return
        savedStateHandle[KEY_FOCUSED_TILE] = tileType.name
        focus.value = tileType
    }

    /**
     * FMSAND-5666: an empty trip is left alone with a notice; any recorded distance, climb or time asks
     * first, with a preview whose end is now - the same elapsed figure the saved hike will carry.
     */
    fun requestTripReset() {
        viewModelScope.launch {
            val trip = saveTouristHikeUseCase.currentTrip()
            val empty = TouristHikeRules.isEmpty(trip)
            val event = if (empty) {
                TripResetEvent.TripEmpty
            } else {
                TripResetEvent.Confirm(
                    TouristHikeRules.fromTrip(trip, TouristHikeSource.PHONE, "", System.currentTimeMillis()),
                )
            }
            tripResetChannel.send(event)
        }
    }

    fun saveAndResetTrip(title: String) {
        viewModelScope.launch {
            val result = saveTouristHikeUseCase.saveAndReset(title, System.currentTimeMillis())
            tripResetChannel.send(if (result.isSuccess) TripResetEvent.Saved else TripResetEvent.SaveFailed)
        }
    }

    fun resetTripWithoutSaving() {
        viewModelScope.launch { feeds.dashboard.resetTrip() }
    }

    fun resetSteps() {
        feeds.dashboard.resetSteps()
    }

    /** FMSAND-5774: flips Metric (°C) <-> Imperial (°F) directly from the Tourist dashboard toolbar. */
    fun toggleUnitSystem() {
        viewModelScope.launch {
            toggleUnitSystemUseCase()
        }
    }

    fun saveSpot(label: String) {
        val snapshot = sensorState.value
        val precise = feeds.dashboard.hasFineLocationPermission()
        viewModelScope.launch {
            spotEventChannel.send(saveTouristSpotUseCase(snapshot, precise, label, System.currentTimeMillis()))
        }
    }

    fun renameSpot(id: String, label: String) {
        viewModelScope.launch { editTouristSpotsUseCase.rename(id, label, System.currentTimeMillis()) }
    }

    fun deleteSpot(id: String) {
        viewModelScope.launch { editTouristSpotsUseCase.delete(id, System.currentTimeMillis()) }
    }

    fun selectSpot(id: String?) {
        viewModelScope.launch { editTouristSpotsUseCase.select(id) }
    }

    /** S4202: start when stopped, freeze when running - one toggle button on the STOPWATCH tile. */
    fun toggleStopwatch() {
        if (stopwatchRunning.value) {
            stopwatchAccumulatedMillis = currentElapsed()
            stopwatchRunning.value = false
            stopwatchTicker?.cancel()
            stopwatchTicker = null
            stopwatchElapsed.value = stopwatchAccumulatedMillis
        } else {
            stopwatchStartMark = SystemClock.elapsedRealtime()
            stopwatchRunning.value = true
            startStopwatchTicker()
        }
        persistStopwatch()
    }

    /** S4202: zeroes the reading and leaves the stopwatch stopped. */
    fun resetStopwatch() {
        stopwatchAccumulatedMillis = 0L
        stopwatchStartMark = 0L
        stopwatchRunning.value = false
        stopwatchTicker?.cancel()
        stopwatchTicker = null
        stopwatchElapsed.value = 0L
        persistStopwatch()
    }

    private fun currentElapsed(): Long {
        if (!stopwatchRunning.value) return stopwatchAccumulatedMillis
        val tick = SystemClock.elapsedRealtime() - stopwatchStartMark
        // A mark from before a reboot reads larger than the clock; nothing ran during the gap.
        return stopwatchAccumulatedMillis + tick.coerceAtLeast(0L)
    }

    /**
     * Half a second keeps the M:SS reading from lagging a visible second behind the flip, at one
     * emission every two telemetry ticks. The coroutine is cancelled the moment the stopwatch stops.
     */
    private fun startStopwatchTicker() {
        stopwatchTicker?.cancel()
        stopwatchTicker = viewModelScope.launch {
            while (isActive) {
                stopwatchElapsed.value = currentElapsed()
                persistElapsed()
                delay(STOPWATCH_TICK_MS)
            }
        }
    }

    private fun persistStopwatch() {
        persistElapsed()
        savedStateHandle[KEY_STOPWATCH_RUNNING] = stopwatchRunning.value
        savedStateHandle[KEY_STOPWATCH_MARK] = stopwatchStartMark
    }

    private fun persistElapsed() {
        savedStateHandle[KEY_STOPWATCH_ELAPSED] = stopwatchElapsed.value
    }

    companion object {
        private const val KEY_FOCUSED_TILE = "tourist_focused_tile"
        private const val KEY_STOPWATCH_ELAPSED = "tourist_stopwatch_elapsed"
        private const val KEY_STOPWATCH_RUNNING = "tourist_stopwatch_running"
        private const val KEY_STOPWATCH_MARK = "tourist_stopwatch_mark"
        private const val STOP_TIMEOUT_MS = 5_000L
        private const val STOPWATCH_TICK_MS = 500L
        private const val TURN_RATE_SAMPLE_MS = 500L
    }
}
