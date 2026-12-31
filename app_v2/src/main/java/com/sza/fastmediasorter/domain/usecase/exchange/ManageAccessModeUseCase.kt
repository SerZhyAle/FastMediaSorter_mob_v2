package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleKnownMembers
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import javax.inject.Inject

/**
 * Local-only switcher for `access-mode` (`Personal` / `Strict`) in Advanced Settings
 * (`WINDOW.md` 0.29 section 4a, `REMOTE-CONTROL` 0.29 rules 32 and 35).
 *
 * Switching `Personal -> Strict` preserves `grants_v3` and `new-devices` templates untouched so prior strict
 * grants return immediately, keeps the circle identity persisted for re-enabling, and clears the published
 * `circle` record on supported servers. Never invocable remotely, via imports, or via server commands (P11).
 */
class ManageAccessModeUseCase internal constructor(
    private val accountsFlow: Flow<List<DeviceExchangeAccountEntry>>,
    private val circleStore: DeviceExchangeCircleStore,
    private val e2eKeyStore: DeviceExchangeE2eKeyStore,
    private val circleMembership: CircleMembershipManager,
    private val publishRecord: suspend (DeviceExchangeAccountEntry, DeviceExchangeCircleRecord?) -> Unit,
) {

    @Inject
    constructor(
        accounts: DeviceExchangeAccountRepository,
        circleStore: DeviceExchangeCircleStore,
        e2eKeyStore: DeviceExchangeE2eKeyStore,
        circleMembership: CircleMembershipManager,
        accountClient: DeviceExchangeAccountClient,
    ) : this(
        accountsFlow = accounts.entries,
        circleStore = circleStore,
        e2eKeyStore = e2eKeyStore,
        circleMembership = circleMembership,
        publishRecord = { entry, record -> accountClient.putCircleRecord(entry, record) },
    )

    /** Live local access mode: `PERSONAL` when any enrolled account is in personal mode, else `STRICT`. */
    val mode: Flow<CircleMode> = combine(
        accountsFlow,
        circleStore.stateChanges.onStart { emit("") },
    ) { entries, _ ->
        val personal = entries.any { entry -> circleStore.state(entry.deviceId).mode == CircleMode.PERSONAL }
        if (personal) CircleMode.PERSONAL else CircleMode.STRICT
    }

    /** True when at least one non-guest exchange entry exists so local access mode can be switched. */
    val canSwitchMode: Flow<Boolean> = combine(
        accountsFlow,
        circleStore.stateChanges.onStart { emit("") },
    ) { entries, _ ->
        entries.any { it.mayProduce }
    }

    /**
     * Switches local access mode for all non-guest accounts on this device.
     * Returns true when every local state transition persisted cleanly.
     */
    suspend fun setMode(targetMode: CircleMode): Boolean {
        val memberEntries = accountsFlow.first().filter { it.mayProduce }
        if (memberEntries.isEmpty()) return false
        var allSaved = true
        for (entry in memberEntries) {
            val current = circleStore.state(entry.deviceId)
            val next = when (targetMode) {
                CircleMode.STRICT -> current.toStrict()
                CircleMode.PERSONAL -> toPersonalState(current)
            }
            if (next.mode != current.mode || next.identity != current.identity) {
                if (!circleStore.save(entry.deviceId, next)) {
                    allSaved = false
                    continue
                }
                val newIdentity = next.identity
                if (targetMode == CircleMode.PERSONAL && current.identity == null && newIdentity != null) {
                    circleStore.saveKnownMembers(
                        entry.deviceId,
                        CircleKnownMembers(newIdentity.circleId, seeded = true, memberDeviceIds = emptySet()),
                    )
                } else {
                    circleStore.clearKnownMembers(entry.deviceId)
                }
            }
            publishRecordBestEffort(entry, next)
        }
        return allSaved
    }

    private fun toPersonalState(current: CircleMembershipState): CircleMembershipState {
        if (current.mode == CircleMode.PERSONAL && current.identity != null) return current
        val existingIdentity = current.identity
        return if (existingIdentity != null) {
            current.link(existingIdentity, emptyMap())
        } else {
            CircleMembershipState.bootstrap()
        }
    }

    private suspend fun publishRecordBestEffort(entry: DeviceExchangeAccountEntry, state: CircleMembershipState) {
        if (!entry.takesPartInCircle) return
        val record = if (state.mode == CircleMode.PERSONAL) {
            val selfKey = e2eKeyStore.existing(entry.deviceId) ?: return
            circleMembership.buildSelfRecord(
                state = state,
                scopeBytes = circleMembership.serverScope(entry),
                selfDeviceId = entry.deviceId,
                selfKemRaw = selfKey.toCoreDeviceKey().publicKey,
            )
        } else {
            null
        }
        try {
            publishRecord(entry, record)
        } catch (error: IOException) {
            Timber.i(error, "ManageAccessModeUseCase: circle-record-put deferred until reconnect")
        } catch (error: GeneralSecurityException) {
            Timber.i(error, "ManageAccessModeUseCase: circle-record-put deferred until reconnect")
        } catch (error: IllegalStateException) {
            error.rethrowIfCancellation()
            Timber.i(error, "ManageAccessModeUseCase: circle-record-put deferred until reconnect")
        }
    }
}
