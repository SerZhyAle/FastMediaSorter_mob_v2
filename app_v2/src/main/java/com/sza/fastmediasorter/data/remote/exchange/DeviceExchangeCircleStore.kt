package com.sza.fastmediasorter.data.remote.exchange

import com.sza.core.exchange.circle.CircleMembershipState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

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
}
