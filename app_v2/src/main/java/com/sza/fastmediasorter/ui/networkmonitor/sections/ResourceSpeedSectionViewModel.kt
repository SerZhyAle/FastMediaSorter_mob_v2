package com.sza.fastmediasorter.ui.networkmonitor.sections

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.networkmonitor.HostProbe
import com.sza.fastmediasorter.domain.networkmonitor.HostProbeResult
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.networkmonitor.GetHistoryNetworkLabelUseCase
import com.sza.fastmediasorter.domain.usecase.networkmonitor.MeasureThroughputUseCase
import com.sza.fastmediasorter.domain.usecase.networkmonitor.ThroughputMode
import com.sza.fastmediasorter.domain.usecase.networkmonitor.ThroughputState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** S2347: how far along the measurement is. The fragment words it in the user's locale. */
enum class ResourceSpeedStatus { CHECKING, MEASURING, COMPLETE, STOPPED }

/**
 * S2347: why a measurement produced no numbers.
 *
 * Each arm owns one sentence and none of them carries raw text: `COMMUNICATION_POLICY` §2.2 keeps
 * exception messages and enum names out of the headline, and the underlying cause is logged instead.
 */
enum class ResourceSpeedError { UNREACHABLE, RESOURCE_MISSING, MEASUREMENT_FAILED, METERED_NETWORK }

data class ResourceSpeedUiState(
    val resources: List<MediaResource> = emptyList(),
    val selectedResourceId: Long? = null, // null means Internet
    val isWritable: Boolean = false,
    val isRunning: Boolean = false,
    val progressFraction: Float = 0f,
    val downMbps: Double? = null,
    val upMbps: Double? = null,
    // S2348: the "run anyway?" question is still open. Separate from the METERED_NETWORK error arm so
    // that answering the question closes the dialog without also erasing the result line behind it.
    val isMeteredWarning: Boolean = false,
    // S5470: the first-time "this sends about 20 MB" question for the Internet-mode test is still open.
    val isTrafficWarning: Boolean = false,
    // SOURCE-PIN 0.1 rule 2: the protected resource whose PIN must be confirmed before any probe or transfer.
    val pinPromptResource: MediaResource? = null,
    val error: ResourceSpeedError? = null,
    val status: ResourceSpeedStatus? = null
)

@HiltViewModel
class ResourceSpeedSectionViewModel @Inject constructor(
    private val measureThroughputUseCase: MeasureThroughputUseCase,
    private val resourceRepository: ResourceRepository,
    private val getHistoryNetworkLabel: GetHistoryNetworkLabelUseCase,
    private val hostProbe: HostProbe
) : ViewModel() {

    private val _uiState = MutableStateFlow(ResourceSpeedUiState())
    val uiState: StateFlow<ResourceSpeedUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null

    /**
     * Per open screen, like the Internet section's address warning: the question is asked once and the answer
     * holds for the rest of the screen, and nothing is stored across launches.
     */
    private var trafficWarned = false

    // Per-session verified source ids (SOURCE-PIN 0.1 rule 2): never shared across sources or new screens.
    private val unlockedResourceIds = mutableSetOf<Long>()
    private var pendingAllowMetered = false

    init {
        viewModelScope.launch {
            resourceRepository.getAllResources().collect { list ->
                _uiState.update { it.copy(resources = list) }
            }
        }
    }

    fun selectResource(resourceId: Long?) {
        // S2348: the pending question names the target it was asked about, so switching target withdraws it
        // along with the result it refused - otherwise the dialog outlives the selection that raised it.
        if (resourceId == null) {
            _uiState.update {
                it.copy(
                    selectedResourceId = null,
                    isWritable = true,
                    isMeteredWarning = false,
                    isTrafficWarning = false,
                    pinPromptResource = null,
                    error = null
                )
            }
        } else {
            val writable = _uiState.value.resources.firstOrNull { it.id == resourceId }?.isWritable ?: false
            _uiState.update {
                it.copy(
                    selectedResourceId = resourceId,
                    isWritable = writable,
                    isMeteredWarning = false,
                    isTrafficWarning = false,
                    pinPromptResource = null,
                    error = null
                )
            }
        }
    }

    fun startSpeedTest(allowMetered: Boolean = false) {
        val current = _uiState.value
        val lockedResource = current.selectedResourceId?.let { id ->
            current.resources.firstOrNull { it.id == id && it.isPinProtected && id !in unlockedResourceIds }
        }
        when {
            current.selectedResourceId == null && !trafficWarned -> {
                _uiState.update { it.copy(isTrafficWarning = true) }
            }
            lockedResource != null -> {
                pendingAllowMetered = allowMetered
                _uiState.update { it.copy(pinPromptResource = lockedResource) }
            }
            else -> launchSpeedTest(current.selectedResourceId, allowMetered)
        }
    }

    fun onPinValidated(resourceId: Long) {
        unlockedResourceIds += resourceId
        val allowMetered = pendingAllowMetered
        pendingAllowMetered = false
        _uiState.update { it.copy(pinPromptResource = null) }
        if (_uiState.value.selectedResourceId == resourceId) {
            launchSpeedTest(resourceId, allowMetered)
        }
    }

    fun onPinDismissed() {
        pendingAllowMetered = false
        _uiState.update { it.copy(pinPromptResource = null) }
    }

    private fun launchSpeedTest(selectedResourceId: Long?, allowMetered: Boolean) {
        val mode = if (selectedResourceId == null) {
            ThroughputMode.Internet
        } else {
            ThroughputMode.Resource(selectedResourceId)
        }

        activeJob?.cancel()
        _uiState.update {
            it.copy(
                isRunning = true,
                progressFraction = 0f,
                downMbps = null,
                upMbps = null,
                isMeteredWarning = false,
                error = null,
                status = ResourceSpeedStatus.CHECKING
            )
        }

        activeJob = viewModelScope.launch {
            // Step 05.4: Ask host probe first before starting transfer
            val targetHost = getTargetHostForMode(mode)
            if (targetHost != null) {
                val reachability = hostProbe.probe(targetHost, REACHABILITY_TIMEOUT_MS)
                if (reachability is HostProbeResult.NotMeasurable) {
                    // The cause and its detail are log material by their own KDoc, never screen text.
                    Timber.d(
                        "Resource speed probe unavailable: %s (%s)",
                        reachability.cause,
                        reachability.detail ?: "no detail"
                    )
                    _uiState.update {
                        it.copy(isRunning = false, error = ResourceSpeedError.UNREACHABLE, status = null)
                    }
                    return@launch
                }
            }

            _uiState.update { it.copy(status = ResourceSpeedStatus.MEASURING) }

            val networkLabel = getHistoryNetworkLabel()
            measureThroughputUseCase(mode, networkLabel, allowMetered).collect { state ->
                onThroughputState(state)
            }
        }
    }

    private fun onThroughputState(state: ThroughputState) {
        when (state) {
            ThroughputState.MeteredNetwork -> _uiState.update {
                it.copy(
                    isRunning = false,
                    isMeteredWarning = true,
                    error = ResourceSpeedError.METERED_NETWORK,
                    status = null
                )
            }
            is ThroughputState.Progress -> _uiState.update { it.copy(progressFraction = state.fraction) }
            is ThroughputState.Complete -> _uiState.update {
                it.copy(
                    isRunning = false,
                    downMbps = state.downMbps,
                    upMbps = state.upMbps,
                    status = ResourceSpeedStatus.COMPLETE
                )
            }
            ThroughputState.ResourceMissing -> _uiState.update {
                it.copy(isRunning = false, error = ResourceSpeedError.RESOURCE_MISSING, status = null)
            }
            is ThroughputState.Failed -> {
                Timber.d("Resource speed measurement failed: %s", state.reason.ifBlank { "no reason given" })
                _uiState.update {
                    it.copy(isRunning = false, error = ResourceSpeedError.MEASUREMENT_FAILED, status = null)
                }
            }
        }
    }

    /**
     * S2348: the screen raises the metered dialog from [ResourceSpeedUiState.isMeteredWarning] alone, so a
     * declined question has to lower the flag or the next state emission rebuilds the same dialog. The
     * [ResourceSpeedError.METERED_NETWORK] arm deliberately survives: the refusal is still the last result.
     */
    fun dismissMeteredWarning() {
        _uiState.update { it.copy(isMeteredWarning = false) }
    }

    /** S5470: accepting the first-time question starts the Internet test; a metered network then asks again. */
    fun confirmTrafficWarning() {
        trafficWarned = true
        _uiState.update { it.copy(isTrafficWarning = false) }
        startSpeedTest()
    }

    fun dismissTrafficWarning() {
        _uiState.update { it.copy(isTrafficWarning = false) }
    }

    fun cancelTest() {
        activeJob?.cancel()
        activeJob = null
        _uiState.update { it.copy(isRunning = false, status = ResourceSpeedStatus.STOPPED) }
    }

    private suspend fun getTargetHostForMode(mode: ThroughputMode): String? = when (mode) {
        ThroughputMode.Internet -> INTERNET_PROBE_HOST
        is ThroughputMode.Resource -> resourceRepository.getResourceById(mode.resourceId)?.probeHost()
    }

    /**
     * Only SMB, SFTP and FTP paths carry a host that answers a reachability probe; they are stored as URIs
     * (`smb://server/share`, `sftp://user@host:22/dir`), so the first path segment is the scheme, never the
     * host. Local, cloud, stream and watch resources skip the probe and go straight to the transfer.
     *
     * Parsed by hand rather than with `java.net.URI`, which rejects the spaces a share name may contain.
     */
    private fun MediaResource.probeHost(): String? {
        if (type !in PROBED_TYPES || !path.contains(SCHEME_SEPARATOR)) return null
        val authority = path.substringAfter(SCHEME_SEPARATOR).substringBefore('/').substringAfterLast('@')
        val host = if (authority.startsWith('[')) {
            authority.substringAfter('[').substringBefore(']')
        } else {
            authority.substringBefore(':')
        }
        return host.ifBlank { null }
    }

    private companion object {
        const val REACHABILITY_TIMEOUT_MS = 3000L
        const val INTERNET_PROBE_HOST = "speed.cloudflare.com"
        const val SCHEME_SEPARATOR = "://"
        val PROBED_TYPES = setOf(ResourceType.SMB, ResourceType.SFTP, ResourceType.FTP)
    }
}
