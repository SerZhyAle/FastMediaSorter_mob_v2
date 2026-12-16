package com.sza.fastmediasorter.domain.remotecontrol.controller

import kotlinx.coroutines.flow.Flow

/** One line of the controller's own record of what it sent (WINDOW.md C3). Arguments are never kept. */
data class RemoteSentCommand(
    val requestId: String,
    val timeMillis: Long,
    val targetDeviceId: String,
    val targetName: String,
    val verb: String,
    /** The target's own manifest summary at the time of sending; the manifest is not kept. */
    val summary: String,
    /** [STATUS_PENDING] until the request ends. */
    val status: String,
    val reason: String?,
    /** The carrier that took it, so a pending Drive line names its polling delay (WINDOW.md C2, rule 24). */
    val transport: RemoteTransport = RemoteTransport.SERVER,
) {
    companion object {
        const val STATUS_PENDING = "pending"

        /** The controller's own reason when no answer came in time (REMOTE-CONTROL rule 13). */
        const val REASON_TIMEOUT = "timeout"

        /** Controller-side reason tokens for closed-set `share add` proposal verdicts (no user path stored). */
        const val REASON_PROPOSAL_QUEUED = "proposal-queued"
        const val REASON_PROPOSAL_DUPLICATE = "proposal-duplicate"
        const val REASON_PROPOSAL_ALREADY_SHARED = "proposal-already-shared"
        const val REASON_PROPOSAL_FULL = "proposal-full"
    }
}

/** The sent record, kept on this phone only. */
interface RemoteSentCommandRepository {
    /** Oldest first. */
    val entries: Flow<List<RemoteSentCommand>>

    suspend fun refresh()

    suspend fun add(command: RemoteSentCommand)

    suspend fun resolve(requestId: String, status: String, reason: String?)
}
