package com.sza.fastmediasorter.domain.remoteschedule

import kotlinx.coroutines.flow.Flow

/** Outcome of asking the person on the phone about a remote schedule change (`DEVICE-EXCHANGE` 1.15 item `FT`). */
enum class RemoteScheduleConsentOutcome {
    ACCEPTED,
    DECLINED,
    DISCONNECTED,
}

/** Plain-word summary shown to the person for a remote `save`, `delete`, or `run` request. */
data class RemoteScheduleConsentDetails(
    val requesterName: String,
    val summary: String,
)

/**
 * Prompts the person on this device within [CONSENT_WINDOW_MS] (60 seconds), clearing immediately if
 * [disconnectSignal] emits while the prompt is open (`F8-07`).
 */
interface RemoteScheduleConsentPrompter {

    suspend fun ask(
        details: RemoteScheduleConsentDetails,
        disconnectSignal: Flow<Unit>,
    ): RemoteScheduleConsentOutcome

    companion object {
        const val CONSENT_WINDOW_MS = 60_000L
    }
}
