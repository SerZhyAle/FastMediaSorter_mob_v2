package com.sza.fastmediasorter.wear.ui.apps.tourist

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.wear.domain.model.UnitSystem
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearTouristDashboardFeeds
import com.sza.fastmediasorter.wear.domain.tourist.TouristMetricType
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristFocusRequests
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristHike
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristState
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTileConfig
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTileMapper
import com.sza.fastmediasorter.wear.domain.tourist.WearWeatherPosition
import com.sza.fastmediasorter.wear.domain.tourist.isOffered
import com.sza.fastmediasorter.wear.domain.usecase.PublishTouristHealthUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ResetWearTouristStepsUseCase
import com.sza.fastmediasorter.wear.domain.usecase.SaveWearTouristHikeUseCase
import com.sza.fastmediasorter.wear.domain.usecase.SaveWearTouristSpotUseCase
import com.sza.fastmediasorter.wear.domain.usecase.WearSaveSpotResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

private const val SUBSCRIPTION_TIMEOUT_MS = 5_000L

/** S4150: at most one report to the phone per interval, and only when a value changed within it. */
private const val HEALTH_PUBLISH_INTERVAL_MS = 5_000L

private data class TouristHealthSample(
    val heartRateBpm: Int?,
    val bodyTemperatureCelsius: Float?,
)

/** Screen-local toggles, held as one flow so the telemetry combine stays inside the typed arity. */
private data class TouristLocalState(
    val isAthleteMode: Boolean = false,
    val isScreenLocked: Boolean = false,
)

private data class TouristCombinedExtras(
    val counterValue: Long,
    val hikes: List<WearTouristHike>,
    val tileConfig: WearTouristTileConfig,
)

/** FMSAND-5666: one-shot outcomes of tapping Reset Trip on the watch. */
sealed interface WearTripResetEvent {
    data object Empty : WearTripResetEvent
    data object ConfirmReset : WearTripResetEvent
    data object Saved : WearTripResetEvent
    data object SaveFailed : WearTripResetEvent
}

/**
 * S3007: ViewModel managing live telemetry, active focus selection and reset actions on Wear OS.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
class TouristViewModel @Inject constructor(
    private val feeds: WearTouristDashboardFeeds,
    private val resetStepsUseCase: ResetWearTouristStepsUseCase,
    preferencesRepository: WearPreferencesRepository,
    private val publishTouristHealthUseCase: PublishTouristHealthUseCase,
    private val saveSpotUseCase: SaveWearTouristSpotUseCase,
    private val saveHikeUseCase: SaveWearTouristHikeUseCase,
    private val focusRequests: WearTouristFocusRequests,
) : ViewModel() {

    private val selectedMetric = MutableStateFlow(TouristMetricType.SPEED)
    private val localState = MutableStateFlow(TouristLocalState())

    // The telemetry source registers its location listeners once, when it is subscribed. A permission
    // granted after that never reaches those listeners, so the grant re-subscribes instead of only
    // re-reading the flag.
    private val telemetryRestartKey = MutableStateFlow(0)

    // Written only while the screen collects the telemetry, so the publisher below never holds a sensor.
    private val healthSample = MutableStateFlow<TouristHealthSample?>(null)

    // S4152: the fix that drives the weather requests, written from the same collection as [healthSample].
    private val weatherPosition = MutableStateFlow<WearWeatherPosition?>(null)

    // Starts with null so the first telemetry frame is not held back until the stored answer is read.
    private val weather = feeds.observeWeather(weatherPosition).onStart { emit(null) }

    // FMSAND-5665: one-shot save outcomes; buffered so a result produced while the screen recomposes is
    // still shown once instead of being dropped.
    private val spotResults = Channel<WearSaveSpotResult>(Channel.BUFFERED)
    val spotEvents: Flow<WearSaveSpotResult> = spotResults.receiveAsFlow()

    // FMSAND-5666: one-shot reset confirmation and save outcomes.
    private val tripResetResults = Channel<WearTripResetEvent>(Channel.BUFFERED)
    val tripResetEvents: Flow<WearTripResetEvent> = tripResetResults.receiveAsFlow()

    init {
        viewModelScope.launch {
            saveHikeUseCase.reconcile()
        }
        viewModelScope.launch {
            feeds.tileConfigRepository.ensureLoaded()
        }
        viewModelScope.launch {
            healthSample
                .filterNotNull()
                .sample(HEALTH_PUBLISH_INTERVAL_MS)
                .collect { publishTouristHealthUseCase(it.heartRateBpm, it.bodyTemperatureCelsius) }
        }
        // FMSAND-5669: a hiking face-slot tap opens on its metric, including while this screen is already open.
        viewModelScope.launch {
            focusRequests.requests.filterNotNull().collect { metric ->
                Timber.d("FMSAND-5669: Tourist opened on $metric from a hiking reading")
                selectMetric(metric)
                focusRequests.consume(metric)
            }
        }
    }

    val uiState: StateFlow<TouristUiState> = combine(
        feeds.observeWaypoint(
            combine(
                telemetryRestartKey.flatMapLatest { feeds.observeTelemetry() }
                    .onEach(::recordHealthSample)
                    .onEach(::recordWeatherPosition),
                weather,
            ) { telemetry, answer -> telemetry.copy(weather = answer) },
        ),
        selectedMetric,
        preferencesRepository.unitSystem,
        localState,
        combine(
            feeds.observeCounter().map { it.value },
            saveHikeUseCase.hikes,
            feeds.tileConfigRepository.config,
        ) { counterValue, hikes, tileConfig -> TouristCombinedExtras(counterValue, hikes, tileConfig) },
    ) { telemetry, metric, unitSystem, local, extras ->
        val offered = TouristMetricType.entries.filter { it.isOffered(telemetry) }
        val visibleMetrics = WearTouristTileMapper.visibleOffered(extras.tileConfig, offered)
        val effectiveFocused = WearTouristTileMapper.effectiveFocus(metric, extras.tileConfig, offered)
        TouristUiState(
            telemetry = telemetry.copy(focusedMetric = effectiveFocused),
            isMetricSystem = unitSystem == UnitSystem.METRIC,
            isAthleteMode = local.isAthleteMode,
            isScreenLocked = local.isScreenLocked,
            counterValue = extras.counterValue,
            recentHikes = extras.hikes,
            visibleMetrics = visibleMetrics,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        initialValue = TouristUiState(),
    )

    fun selectMetric(metric: TouristMetricType) {
        selectedMetric.value = metric
    }

    private fun recordHealthSample(telemetry: WearTouristState) {
        if (telemetry.heartRateBpm == null && telemetry.bodyTemperatureCelsius == null) return
        healthSample.value = TouristHealthSample(telemetry.heartRateBpm, telemetry.bodyTemperatureCelsius)
    }

    private fun recordWeatherPosition(telemetry: WearTouristState) {
        val latitude = telemetry.latitude ?: return
        val longitude = telemetry.longitude ?: return
        weatherPosition.value = WearWeatherPosition(latitude, longitude)
    }

    fun toggleAthleteMode() {
        localState.value = localState.value.copy(isAthleteMode = !localState.value.isAthleteMode)
    }

    fun setScreenLocked(locked: Boolean) {
        localState.value = localState.value.copy(isScreenLocked = locked)
    }

    /** FMSAND-5665: saves the current fix as the arrow's target; the wet-touch lock blocks it. */
    fun saveSpot(label: String) {
        if (localState.value.isScreenLocked) return
        viewModelScope.launch {
            val result = saveSpotUseCase(uiState.value.telemetry, label, System.currentTimeMillis())
            spotResults.send(result)
        }
    }

    fun refreshPermissionState() {
        telemetryRestartKey.value += 1
    }

    /** FMSAND-5666: empty trips leave telemetry untouched with a notice; recorded trips ask first. */
    fun requestResetTrip() {
        if (localState.value.isScreenLocked) return
        viewModelScope.launch {
            val event = if (saveHikeUseCase.isTripEmpty()) {
                WearTripResetEvent.Empty
            } else {
                WearTripResetEvent.ConfirmReset
            }
            tripResetResults.send(event)
        }
    }

    /** FMSAND-5666: writes the walk before resetting; failure leaves the trip untouched. */
    fun saveAndResetTrip(defaultTitle: String) {
        if (localState.value.isScreenLocked) return
        viewModelScope.launch {
            val saved = saveHikeUseCase.saveAndReset(defaultTitle)
            tripResetResults.send(if (saved.isSuccess) WearTripResetEvent.Saved else WearTripResetEvent.SaveFailed)
        }
    }

    fun resetTrip() {
        viewModelScope.launch {
            saveHikeUseCase.resetWithoutSaving()
        }
    }

    fun resetSteps() {
        viewModelScope.launch {
            resetStepsUseCase()
        }
    }
}
