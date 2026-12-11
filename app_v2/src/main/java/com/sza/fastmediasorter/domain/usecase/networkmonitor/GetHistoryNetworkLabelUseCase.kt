package com.sza.fastmediasorter.domain.usecase.networkmonitor

import com.sza.fastmediasorter.domain.model.networkmonitor.historyNetworkLabel
import com.sza.fastmediasorter.domain.repository.NetworkMonitorRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * The history label of the active network, for a screen that does not already collect the snapshot:
 * one sample at the moment of the action.
 */
class GetHistoryNetworkLabelUseCase @Inject constructor(
    private val networkMonitorRepository: NetworkMonitorRepository,
) {
    suspend operator fun invoke(): String =
        withTimeoutOrNull(SNAPSHOT_TIMEOUT_MS) { networkMonitorRepository.observeSnapshot().first() }
            .historyNetworkLabel()

    private companion object {
        /** A history row is not worth delaying the measurement the user asked for by more than this. */
        const val SNAPSHOT_TIMEOUT_MS = 1_000L
    }
}
