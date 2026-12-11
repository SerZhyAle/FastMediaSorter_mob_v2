package com.sza.fastmediasorter.ui.networkmonitor.sections

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.networkmonitor.ActiveLink
import com.sza.fastmediasorter.domain.model.networkmonitor.MonitorSection
import com.sza.fastmediasorter.domain.model.networkmonitor.NetworkMonitorSnapshot
import com.sza.fastmediasorter.domain.model.networkmonitor.SignalSample
import com.sza.fastmediasorter.domain.model.networkmonitor.SignalSeries
import com.sza.fastmediasorter.domain.model.networkmonitor.TrafficRate
import com.sza.fastmediasorter.domain.model.networkmonitor.historyNetworkLabel
import com.sza.fastmediasorter.domain.repository.NetworkMonitorRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.networkmonitor.CgnatVerdict
import com.sza.fastmediasorter.domain.usecase.networkmonitor.CheckSelectedResourceUseCase
import com.sza.fastmediasorter.domain.usecase.networkmonitor.ExternalIpState
import com.sza.fastmediasorter.domain.usecase.networkmonitor.ObserveTrafficRateUseCase
import com.sza.fastmediasorter.domain.usecase.networkmonitor.ResolveExternalIpUseCase
import com.sza.fastmediasorter.domain.usecase.networkmonitor.ResourceCheckState
import com.sza.fastmediasorter.ui.networkmonitor.helpers.ChartWindowEvent
import com.sza.fastmediasorter.ui.networkmonitor.helpers.ChartWindowResetManager
import com.sza.fastmediasorter.ui.networkmonitor.helpers.ExternalIpSessionStore
import com.sza.fastmediasorter.ui.networkmonitor.helpers.appendSample
import com.sza.fastmediasorter.ui.networkmonitor.helpers.collectingSignalWindow
import com.sza.fastmediasorter.ui.networkmonitor.helpers.emptySignalWindow
import com.sza.fastmediasorter.ui.networkmonitor.helpers.withChartResets
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** S1433: the manual checks the Internet section runs itself. */
enum class InternetAction { RESOURCE_CHECK, EXTERNAL_IP }

/** S1433: what the section must say before it reveals the user's address. */
enum class InternetConfirmation { EXTERNAL_IP_DISCLOSURE }

/** S1433: one saved resource the resource check can be pointed at. */
data class InternetResource(val id: Long, val name: String, val isPinProtected: Boolean = false)

/** S1433: how the last finished operation ended. */
sealed interface InternetActionResult {

    data class ExternalIp(val address: String, val verdict: CgnatVerdict) : InternetActionResult

    /** No echo service answered, so there is no address and no CGNAT comparison to report. */
    data object ExternalIpUnavailable : InternetActionResult

    data class ResourceReachable(val detail: String) : InternetActionResult

    /**
     * Carries no reason text. The repository's raw failure text is a developer's message, which
     * `COMMUNICATION_POLICY` §2.2 keeps out of the headline; it is logged instead, where a developer
     * reading a bug report can still find it.
     */
    data object ResourceUnreachable : InternetActionResult

    data object ResourceMissing : InternetActionResult
}

/**
 * S1433: the live half of the section - the path diagram's facts and the traffic chart.
 *
 * [hasInternet] is the platform's own validation verdict rather than a reachability guess: a network can be
 * connected and useless, and only that flag tells the two apart.
 */
data class InternetSectionUiState(
    val link: ActiveLink?,
    val hasInternet: Boolean,
    val traffic: MonitorSection<SignalSeries>,
    val currentRate: TrafficRate?,
) {

    companion object {

        val Empty = InternetSectionUiState(
            link = null,
            hasInternet = false,
            traffic = emptySignalWindow(),
            currentRate = null,
        )
    }
}

/** S1433: what the manual half of the section is doing right now. */
data class InternetActionState(
    val running: InternetAction? = null,
    val result: InternetActionResult? = null,
    val confirmation: InternetConfirmation? = null,
    val pinPromptResource: MediaResource? = null,
)

/**
 * S1433: composes the Internet and resources subscreen and owns its two manual checks.
 *
 * One operation at a time, by construction: every action replaces [activeJob], so a second tap cannot leave
 * one check running behind another and the cancel affordance always refers to something unambiguous.
 *
 * Nothing here starts on its own. The tactical plan's "no automatic traffic" invariant is kept by there
 * being no automatic caller at all - each `run*` is reachable only from [onActionRequested], and the one
 * that reveals the address passes through [confirmationFor] first.
 */
@HiltViewModel
class InternetSectionViewModel @Inject constructor(
    repository: NetworkMonitorRepository,
    observeTrafficRate: ObserveTrafficRateUseCase,
    private val resourceRepository: ResourceRepository,
    private val resolveExternalIp: ResolveExternalIpUseCase,
    private val externalIpSessionStore: ExternalIpSessionStore,
    private val checkSelectedResource: CheckSelectedResourceUseCase,
) : ViewModel() {

    private val snapshot: StateFlow<NetworkMonitorSnapshot?> = repository.observeSnapshot()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)

    private val chartResets = ChartWindowResetManager()

    val uiState: StateFlow<InternetSectionUiState> = combine(
        snapshot,
        observeTrafficRate()
            .withChartResets(chartResets.resets)
            .scan(TrafficWindow.EMPTY) { window, event ->
                when (event) {
                    is ChartWindowEvent.Sample -> window.fold(event.reading)
                    is ChartWindowEvent.Reset -> TrafficWindow.RESTARTED
                }
            },
    ) { current, traffic -> current.toUiState(traffic) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), InternetSectionUiState.Empty)

    /**
     * Starts the traffic window over.
     *
     * The retained rate goes with it: a rate is a delta between two readings, and keeping the pre-reset one
     * would make the first point after the restart a spike nobody measured (S1853).
     */
    fun onChartResetRequested() {
        chartResets.reset(ChartWindowResetManager.SINGLE_CHART)
    }

    val resources: StateFlow<List<InternetResource>> = resourceRepository.getAllResources()
        .map { saved ->
            saved.filter { it.type in CHECKABLE_TYPES }
                .map { InternetResource(it.id, it.name, it.isPinProtected) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())

    private val _actionState = MutableStateFlow(InternetActionState())
    val actionState: StateFlow<InternetActionState> = _actionState.asStateFlow()

    /**
     * Null means the internet itself rather than a saved resource - the picker's first entry.
     *
     * The only copy of the selection: it outlives a host recreation, so the picker derives its position
     * from it instead of keeping an index of its own that would restart at the internet.
     */
    var selectedResourceId: Long? = null
        private set

    private var activeJob: Job? = null

    private var pendingAction: InternetAction? = null

    /**
     * Which actions have already shown their one-time warning this session.
     *
     * Per open screen rather than persisted: the warning exists so nobody reveals their address without
     * meaning to, and a flag stored across installs would silence it for a user who has forgotten it.
     */
    private val warned = mutableSetOf<InternetAction>()

    // Per-session verified source ids (SOURCE-PIN 0.1 rule 2): never shared across sources or new screens.
    private val unlockedResourceIds = mutableSetOf<Long>()

    fun onResourceSelected(resourceId: Long?) {
        selectedResourceId = resourceId
        _actionState.update { it.copy(pinPromptResource = null) }
    }

    fun onActionRequested(action: InternetAction) {
        val confirmation = confirmationFor(action)
        when {
            confirmation != null -> {
                pendingAction = action
                _actionState.update { it.copy(confirmation = confirmation) }
            }
            action == InternetAction.RESOURCE_CHECK -> requestResourceCheck()
            else -> start(action)
        }
    }

    fun onPinValidated(resourceId: Long) {
        unlockedResourceIds += resourceId
        _actionState.update { it.copy(pinPromptResource = null) }
        if (selectedResourceId == resourceId) {
            start(InternetAction.RESOURCE_CHECK)
        }
    }

    fun onPinDismissed() {
        _actionState.update { it.copy(pinPromptResource = null) }
    }

    private fun requestResourceCheck() {
        val resourceId = selectedResourceId ?: return
        viewModelScope.launch {
            val resource = resourceRepository.getResourceById(resourceId)
            if (resource != null && resource.isPinProtected && resource.id !in unlockedResourceIds) {
                _actionState.update { it.copy(pinPromptResource = resource) }
            } else {
                start(InternetAction.RESOURCE_CHECK)
            }
        }
    }

    fun onConfirmationAccepted() {
        val action = pendingAction ?: return
        pendingAction = null
        warned += action
        _actionState.update { it.copy(confirmation = null) }
        start(action)
    }

    fun onConfirmationDismissed() {
        pendingAction = null
        _actionState.update { it.copy(confirmation = null) }
    }

    /** Cancelling clears the running action here rather than in the job, which is already gone. */
    fun onCancelRequested() {
        activeJob?.cancel()
        activeJob = null
        _actionState.update { it.copy(running = null) }
    }

    private fun start(action: InternetAction) {
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _actionState.value = InternetActionState(running = action)
            try {
                run(action)
            } finally {
                _actionState.update { it.copy(running = null) }
            }
        }
    }

    private suspend fun run(action: InternetAction) = when (action) {
        InternetAction.EXTERNAL_IP -> runExternalIp()
        InternetAction.RESOURCE_CHECK -> runResourceCheck()
    }

    private suspend fun runExternalIp() = resolveExternalIp(networkLabel()).collect { state ->
        when (state) {
            ExternalIpState.Resolving -> Unit
            is ExternalIpState.Resolved -> {
                externalIpSessionStore.update(state.address)
                setResult(InternetActionResult.ExternalIp(state.address, state.verdict))
            }
            ExternalIpState.Unavailable -> {
                externalIpSessionStore.clear()
                setResult(InternetActionResult.ExternalIpUnavailable)
            }
        }
    }

    private suspend fun runResourceCheck() {
        val resourceId = selectedResourceId ?: return
        checkSelectedResource(resourceId, networkLabel()).collect { state ->
            when (state) {
                ResourceCheckState.Checking -> Unit
                is ResourceCheckState.Reachable ->
                    setResult(InternetActionResult.ResourceReachable(state.detail))
                is ResourceCheckState.Unreachable -> {
                    Timber.i("Network Monitor resource check failed: %s", state.reason)
                    setResult(InternetActionResult.ResourceUnreachable)
                }
                ResourceCheckState.ResourceMissing -> setResult(InternetActionResult.ResourceMissing)
            }
        }
    }

    /** The address disclosure is a fact the user needs to hear once per session; a resource check needs none. */
    private fun confirmationFor(action: InternetAction): InternetConfirmation? = when (action) {
        InternetAction.EXTERNAL_IP ->
            if (action in warned) null else InternetConfirmation.EXTERNAL_IP_DISCLOSURE
        InternetAction.RESOURCE_CHECK -> null
    }

    /**
     * The label the history row carries, built here because this screen already holds the snapshot -
     * resolving it inside a use case would start device observation for the length of one measurement.
     */
    private fun networkLabel(): String = snapshot.value.historyNetworkLabel()

    private fun setResult(result: InternetActionResult) {
        _actionState.update { it.copy(result = result) }
    }

    private companion object {

        /**
         * The types `testConnection` really tests. Every other one answers "success" without touching a
         * network, which this screen would then report and store as a check that happened.
         */
        val CHECKABLE_TYPES = setOf(ResourceType.SMB, ResourceType.SFTP, ResourceType.FTP)
    }
}

/**
 * The traffic chart's accumulated window plus the reading it ends on.
 *
 * Both come from one fold rather than two collections of the same sampler: the counters are read once a
 * second and reading them twice would double the work for one screen.
 */
private data class TrafficWindow(
    val series: MonitorSection<SignalSeries>,
    val latest: TrafficRate?,
) {

    fun fold(section: MonitorSection<TrafficRate>): TrafficWindow {
        val rate = section.data
        val reading = if (rate == null) {
            MonitorSection.absent<SignalSample>(section.availability)
        } else {
            MonitorSection.available(SignalSample(rate.takenAtMillis, rate.totalBytesPerSecond))
        }
        return TrafficWindow(series.appendSample(reading), rate)
    }

    companion object {

        val EMPTY = TrafficWindow(emptySignalWindow(), null)

        /** After a restart the source is unchanged, so the chart collects rather than naming a reason. */
        val RESTARTED = TrafficWindow(collectingSignalWindow(), null)
    }
}

private fun NetworkMonitorSnapshot?.toUiState(traffic: TrafficWindow): InternetSectionUiState {
    val active = this?.networks?.firstOrNull { it.isActive }
    return InternetSectionUiState(
        link = this?.activeLink,
        hasInternet = active?.hasValidatedInternet == true,
        traffic = traffic.series,
        currentRate = traffic.latest,
    )
}
