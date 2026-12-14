package com.sza.fastmediasorter.domain.remotecontrol.controller

import com.google.gson.JsonObject
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.domain.exchange.RemoteCommandOutbound
import com.sza.fastmediasorter.domain.exchange.RemoteCommandSendManager
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.io.IOException
import java.util.UUID
import javax.inject.Inject

/**
 * What the person asks of one target: [verb] with [args], and the words the sent record keeps for it. [entryIdentity]
 * is the exchange account entry a [RemoteTransport.SERVER] order goes through; a Drive order has none.
 */
data class RemoteCommandOrder(
    val entryIdentity: String?,
    val targetDeviceId: String,
    val targetKem: String?,
    val targetName: String,
    val verb: String,
    val summary: String,
    val args: JsonObject,
    val verbTimeoutMs: Long,
    val transport: RemoteTransport = RemoteTransport.SERVER,
    val riskClass: RemoteRiskClass? = null,
    val recordInSentLog: Boolean = true,
)

/**
 * Sends one command and records it (WINDOW.md C3). The work runs in the application scope, so a window closed while
 * the target still asks its person neither cancels the request nor loses its outcome. The order's transport is the
 * one place the carrier is decided: the exchange server, or Google Drive (REMOTE-CONTROL rule 25).
 */
class SendRemoteCommandUseCase @Inject constructor(
    private val accounts: ManageExchangeAccountsUseCase,
    private val sender: RemoteCommandSendManager,
    private val driveSender: DriveCommandSendManager,
    private val sent: RemoteSentCommandRepository,
    @ApplicationScope private val scope: CoroutineScope,
) {

    operator fun invoke(order: RemoteCommandOrder): Deferred<RemoteSendOutcome> = scope.async {
        val requestId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        if (order.recordInSentLog) {
            sent.add(
                RemoteSentCommand(
                    requestId = requestId,
                    timeMillis = now,
                    targetDeviceId = order.targetDeviceId,
                    targetName = order.targetName,
                    verb = order.verb,
                    summary = order.summary,
                    status = RemoteSentCommand.STATUS_PENDING,
                    reason = null,
                    transport = order.transport,
                ),
            )
        }
        val outcome = exchange(requestId, order, now)
        if (order.recordInSentLog) {
            val (status, reason) = recordOf(outcome)
            sent.resolve(requestId, status, reason)
        }
        outcome
    }

    private suspend fun exchange(requestId: String, order: RemoteCommandOrder, now: Long): RemoteSendOutcome {
        val payload = RemoteCommandRequestCodec.payload(order.verb, order.args, now) ?: return RemoteSendOutcome.NotSent
        return try {
            when (order.transport) {
                RemoteTransport.SERVER -> overServer(requestId, order, payload)
                RemoteTransport.VIA_GD -> driveSender.exchange(
                    DriveCommandOutbound(
                        targetDeviceId = order.targetDeviceId,
                        targetDeviceName = order.targetName,
                        targetKem = order.targetKem,
                        requestId = requestId,
                        payload = payload,
                        extraWaitSeconds = driveExtraWaitSeconds(order),
                    ),
                )
            }
        } catch (e: IOException) {
            Timber.w(e, "Command not sent: the trusted keys could not be read")
            RemoteSendOutcome.NotSent
        }
    }

    private fun driveExtraWaitSeconds(order: RemoteCommandOrder): Long =
        if (order.riskClass == RemoteRiskClass.DEVICE_POWER) {
            RemoteCommandRequestCodec.powerEffectiveWaitSeconds(order.args)
        } else {
            0L
        }

    private suspend fun overServer(
        requestId: String,
        order: RemoteCommandOrder,
        payload: JsonObject,
    ): RemoteSendOutcome {
        val entry = accounts.entries.first().firstOrNull { it.identity == order.entryIdentity }
            ?: return RemoteSendOutcome.NotSent
        val wait = RemoteCommandRequestCodec.waitMillis(order.verbTimeoutMs, order.riskClass, order.args)
        return sender.exchange(
            RemoteCommandOutbound(entry, order.targetDeviceId, order.targetKem, requestId, payload, wait),
        )
    }

    companion object {
        const val REASON_NOT_SENT = "not-sent"
        private const val KEY_PROPOSAL = "proposal"
        private const val PROPOSAL_QUEUED = "queued"
        private const val PROPOSAL_DUPLICATE = "duplicate"
        private const val PROPOSAL_ALREADY_SHARED = "already-shared"
        private const val PROPOSAL_FULL = "full"

        /** The status and reason a sent line keeps; a clear `not-permitted` reads like the target's own refusal. */
        fun recordOf(outcome: RemoteSendOutcome): Pair<String, String?> = when (outcome) {
            is RemoteSendOutcome.Answered -> outcome.status to (outcome.reason ?: proposalReason(outcome))
            is RemoteSendOutcome.ServerRefused -> if (outcome.reason == RemoteCommandAnswer.REASON_NOT_PERMITTED) {
                RemoteCommandAnswer.STATUS_REFUSED to outcome.reason
            } else {
                RemoteCommandAnswer.STATUS_FAILED to outcome.reason
            }
            RemoteSendOutcome.TimedOut -> RemoteCommandAnswer.STATUS_FAILED to RemoteSentCommand.REASON_TIMEOUT
            RemoteSendOutcome.NotSent -> RemoteCommandAnswer.STATUS_FAILED to REASON_NOT_SENT
            RemoteSendOutcome.SealedFailed -> RemoteCommandLogEntry.STATUS_SEALED_FAILED to null
        }

        private fun proposalReason(outcome: RemoteSendOutcome.Answered): String? {
            if (outcome.status != RemoteCommandAnswer.STATUS_ACCEPTED) return null
            val proposal = outcome.data
                ?.get(KEY_PROPOSAL)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString
                ?.trim()
            return when (proposal) {
                PROPOSAL_QUEUED -> RemoteSentCommand.REASON_PROPOSAL_QUEUED
                PROPOSAL_DUPLICATE -> RemoteSentCommand.REASON_PROPOSAL_DUPLICATE
                PROPOSAL_ALREADY_SHARED -> RemoteSentCommand.REASON_PROPOSAL_ALREADY_SHARED
                PROPOSAL_FULL -> RemoteSentCommand.REASON_PROPOSAL_FULL
                else -> null
            }
        }
    }
}
