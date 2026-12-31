package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryView
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import javax.inject.Inject

/**
 * Keeps personal-mode (`circle-v1`) and auto-attach exchange folder discovery live while the main
 * resources surface is active (REMOTE-CONTROL 0.29 rule 33, DEVICE-EXCHANGE 1.43-1.47).
 *
 * Stays dormant when this flavor does not ship local-network sources (e.g. `lite`) or when no
 * account entry is linked in `personal` mode or configured with `autoAttach`, so idle installs open
 * zero exchange streams.
 */
class ObservePersonalExchangeDiscoveryUseCase @Inject constructor(
    private val mediaCapabilities: MediaCapabilities,
    private val accounts: DeviceExchangeAccountRepository,
    private val circleStore: DeviceExchangeCircleStore,
    private val attachResources: AttachExchangeResourcesUseCase,
) {

    @OptIn(ExperimentalCoroutinesApi::class)
    operator fun invoke(): Flow<ExchangeDirectoryView> {
        if (!mediaCapabilities.supportsLocalNetworkSources) return emptyFlow()
        val shouldDiscover = combine(
            accounts.entries,
            circleStore.stateChanges.onStart { emit(INITIAL_SIGNAL) },
        ) { entries, _ -> hasActiveDiscoveryEntry(entries) }
            .distinctUntilChanged()
        return shouldDiscover.flatMapLatest { active ->
            if (active) attachResources.observe() else emptyFlow()
        }
    }

    private suspend fun hasActiveDiscoveryEntry(entries: List<DeviceExchangeAccountEntry>): Boolean =
        entries.any { entry ->
            entry.isLive && (
                entry.autoAttach || circleStore.state(entry.deviceId).let { state ->
                    state.mode == CircleMode.PERSONAL && state.identity != null
                }
                )
        }

    private companion object {
        const val INITIAL_SIGNAL = ""
    }
}
