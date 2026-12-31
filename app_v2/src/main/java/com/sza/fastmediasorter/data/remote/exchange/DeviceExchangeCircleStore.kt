package com.sza.fastmediasorter.data.remote.exchange

import com.sza.core.exchange.circle.CircleMembershipState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Persisted local memory of circle members already known to this device (`REMOTE-CONTROL` 0.42,
 * `WINDOW.md` section 4a). Stored encrypted locally and never leaves the device.
 */
data class CircleKnownMembers(
    val circleId: String,
    val seeded: Boolean,
    val memberDeviceIds: Set<String>,
)

/**
 * Keystore-backed storage for per-device `circle-v1` membership state (`circleId`, `circleSecret`,
 * `epoch`, `epochBoxHash`, `CircleMode`, trusted/removed sets) and `DEVICE-EXCHANGE` 1.46-1.47
 * (`JG`/`JH`) retained peers. Strictly excluded from backups, settings exports, `.fmscfg`, Wear
 * DataItems, and logs (DEVICE-EXCHANGE 1.43 section 67.3).
 */
interface DeviceExchangeCircleStore {

    /** Emits `deviceId` whenever its circle state or retained-peer set is saved or forgotten. */
    val stateChanges: Flow<String>
        get() = emptyFlow()

    /** Returns the persisted state for [deviceId], or null when absent or undecryptable. */
    suspend fun existing(deviceId: String): CircleMembershipState?

    /** Returns the persisted state for [deviceId], defaulting to [CircleMembershipState.strict]. */
    suspend fun state(deviceId: String): CircleMembershipState =
        existing(deviceId) ?: CircleMembershipState.strict()

    /** Persists [state] encrypted under the device Keystore key; returns false if encryption fails. */
    suspend fun save(deviceId: String, state: CircleMembershipState): Boolean

    /** Erases all stored circle state and retained peers for [deviceId]. */
    suspend fun forget(deviceId: String)

    /** Pre-link non-circle pinned peers retained for strict shares/broadcasts (`JG`/`JH`). */
    suspend fun retainedPeers(deviceId: String): Map<String, String> = emptyMap()

    /** Persists the `JG`/`JH` retained-peer map encrypted in the device Keystore store. */
    suspend fun saveRetainedPeers(deviceId: String, peers: Map<String, String>): Boolean = true

    /** Erases stored `JG`/`JH` retained peers for [deviceId]. */
    suspend fun forgetRetainedPeers(deviceId: String) = Unit

    /** Returns persisted known-members memory for [deviceId], or null when absent/unseeded. */
    suspend fun knownMembers(deviceId: String): CircleKnownMembers? = null

    /** Persists [known] encrypted in the local Keystore store; never leaves the device. */
    suspend fun saveKnownMembers(deviceId: String, known: CircleKnownMembers): Boolean = true

    /** Clears known-members memory for [deviceId] so the next directory list seeds without a notice. */
    suspend fun clearKnownMembers(deviceId: String) = Unit

    /** Local-only devices evicted in a concurrent tie-breaker awaiting follow-up rotation `E' -> E'+1` (1.63 KD). */
    suspend fun pendingEvictionDeviceIds(deviceId: String): Set<String> = emptySet()

    /** Persists [deviceIds] encrypted in local circle storage; clears the key when empty. */
    suspend fun savePendingEvictionDeviceIds(deviceId: String, deviceIds: Set<String>): Boolean = true
}
