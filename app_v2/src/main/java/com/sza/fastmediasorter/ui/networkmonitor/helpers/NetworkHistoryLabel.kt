package com.sza.fastmediasorter.ui.networkmonitor.helpers

import com.sza.fastmediasorter.domain.model.networkmonitor.NetworkMonitorSnapshot
import com.sza.fastmediasorter.domain.model.networkmonitor.NetworkTransport
import com.sza.fastmediasorter.domain.repository.NetworkMonitorRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Written into the exported history, never translated - hence a literal rather than a string key. */
private const val UNKNOWN_NETWORK = "unknown"

/** A history row is not worth delaying the measurement the user asked for by more than this. */
private const val SNAPSHOT_TIMEOUT_MS = 1_000L

/** The active network as a history row records it: the Wi-Fi name, otherwise the transport. */
fun NetworkMonitorSnapshot?.historyNetworkLabel(): String {
    val active = this?.networks?.firstOrNull { it.isActive } ?: return UNKNOWN_NETWORK
    val wifiName = if (active.transport == NetworkTransport.WIFI) this?.wifi?.data?.ssid else null
    return wifiName ?: active.transport.name
}

/** For a screen that does not already collect the snapshot: one sample at the moment of the action. */
suspend fun NetworkMonitorRepository.currentHistoryNetworkLabel(): String =
    withTimeoutOrNull(SNAPSHOT_TIMEOUT_MS) { observeSnapshot().first() }.historyNetworkLabel()
