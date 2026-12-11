package com.sza.fastmediasorter.domain.model.networkmonitor

/** Written into the exported history, never translated - hence a literal rather than a string key. */
private const val UNKNOWN_NETWORK = "unknown"

/** The active network as a history row records it: the Wi-Fi name, otherwise the transport. */
fun NetworkMonitorSnapshot?.historyNetworkLabel(): String {
    val active = this?.networks?.firstOrNull { it.isActive } ?: return UNKNOWN_NETWORK
    val wifiName = if (active.transport == NetworkTransport.WIFI) this?.wifi?.data?.ssid else null
    return wifiName ?: active.transport.name
}
