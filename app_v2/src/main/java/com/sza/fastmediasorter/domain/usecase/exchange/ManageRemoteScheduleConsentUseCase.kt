package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.data.repository.settings.RemoteScheduleConsentStore
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentPolicy
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

/** Reads and updates the persisted incoming remote-schedule consent policy. */
class ManageRemoteScheduleConsentUseCase @Inject constructor(
    private val consentStore: RemoteScheduleConsentStore,
) {
    val policy: Flow<RemoteScheduleConsentPolicy> = consentStore.policy

    suspend fun setPolicy(policy: RemoteScheduleConsentPolicy) {
        consentStore.setPolicy(policy)
    }
}
