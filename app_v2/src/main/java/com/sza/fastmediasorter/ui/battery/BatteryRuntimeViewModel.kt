package com.sza.fastmediasorter.ui.battery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.domain.model.WatchBatteryReport
import com.sza.fastmediasorter.domain.model.devicestatus.BatteryRuntimeSnapshot
import com.sza.fastmediasorter.domain.usecase.ObserveWearCompanionEnabledUseCase
import com.sza.fastmediasorter.domain.usecase.devicestatus.ObserveWatchBatteryReportUseCase
import com.sza.fastmediasorter.domain.usecase.devicestatus.ReadBatteryRuntimeSnapshotUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * S5265: UI state consumed by [BatteryRuntimeDialogFragment].
 */
data class BatteryRuntimeUiState(
    val phone: BatteryRuntimeSnapshot? = null,
    val watch: WatchBatteryReport? = null,
    val showWatchSection: Boolean = false,
    val isWatchStale: Boolean = false,
    val nowMs: Long = System.currentTimeMillis(),
    val isRefreshing: Boolean = false
)

/**
 * S5265: drives the phone battery drain and remaining-time dialog, polling local telemetry
 * every 10 s while open and requesting fresh telemetry from the paired Wear OS watch.
 */
@HiltViewModel
class BatteryRuntimeViewModel @Inject constructor(
    private val readBatteryRuntimeSnapshot: ReadBatteryRuntimeSnapshotUseCase,
    private val observeWatchBatteryReport: ObserveWatchBatteryReportUseCase,
    observeWearCompanionEnabled: ObserveWearCompanionEnabledUseCase,
    private val mediaCapabilities: MediaCapabilities
) : ViewModel() {

    private val localSnapshot = MutableStateFlow<BatteryRuntimeSnapshot?>(null)
    private val refreshing = MutableStateFlow(false)

    val uiState: StateFlow<BatteryRuntimeUiState> = combine(
        localSnapshot,
        observeWatchBatteryReport(),
        observeWearCompanionEnabled(),
        refreshing
    ) { phone, watch, wearCompanionEnabled, isRefreshing ->
        val nowMs = System.currentTimeMillis()
        val showWatch = mediaCapabilities.supportsWearCompanion && wearCompanionEnabled
        val isStale = watch != null && observeWatchBatteryReport.isStale(watch, nowMs)
        BatteryRuntimeUiState(
            phone = phone,
            watch = watch,
            showWatchSection = showWatch,
            isWatchStale = isStale,
            nowMs = nowMs,
            isRefreshing = isRefreshing
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = BatteryRuntimeUiState(
            showWatchSection = mediaCapabilities.supportsWearCompanion
        )
    )

    init {
        viewModelScope.launch {
            if (mediaCapabilities.supportsWearCompanion) {
                observeWatchBatteryReport.requestRefresh()
            }
            while (true) {
                localSnapshot.value = readBatteryRuntimeSnapshot()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    /** Refreshes local battery readings and requests an immediate update from the paired watch. */
    fun refresh() {
        viewModelScope.launch {
            refreshing.value = true
            try {
                localSnapshot.value = readBatteryRuntimeSnapshot()
                if (mediaCapabilities.supportsWearCompanion) {
                    observeWatchBatteryReport.requestRefresh()
                }
            } finally {
                refreshing.value = false
            }
        }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 10_000L
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}
