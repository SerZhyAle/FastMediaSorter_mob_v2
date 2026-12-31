package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText

/**
 * The words under a verb (WINDOW.md C2): the answer's data, or the refusal in the words of DEVICE-EXCHANGE item GE
 * with its next step. The sentence a target writes for its own log is never shown (REMOTE-CONTROL rule 5).
 */
internal object RemoteTargetAnswerText {

    fun text(context: Context, outcome: RemoteSendOutcome, targetProduct: String? = null): String = when (outcome) {
        is RemoteSendOutcome.Answered -> answered(context, outcome, targetProduct)
        is RemoteSendOutcome.ServerRefused -> row(context, serverRow(outcome.reason), targetProduct)
        RemoteSendOutcome.TimedOut -> row(context, ExchangeMessage.COMMAND_TIMEOUT, targetProduct)
        RemoteSendOutcome.NotSent -> row(context, ExchangeMessage.UNREACHABLE_SERVER, targetProduct)
        RemoteSendOutcome.SealedFailed -> row(context, ExchangeMessage.SEALED_FAILED, targetProduct)
    }

    /** The refusal of the command list itself: nothing was chosen yet, so it must not speak of "this command". */
    fun listText(context: Context, outcome: RemoteSendOutcome, targetProduct: String? = null): String {
        val reason = when (outcome) {
            is RemoteSendOutcome.Answered -> outcome.reason
            // The server's clear refusal is the guest-account row, worded by [serverRow].
            is RemoteSendOutcome.ServerRefused ->
                outcome.reason.takeIf { it != RemoteCommandAnswer.REASON_NOT_PERMITTED }
            else -> null
        }
        return if (ExchangeMessage.ofCommand(reason) == ExchangeMessage.COMMAND_NOT_PERMITTED) {
            context.getString(R.string.external_control_list_not_permitted)
        } else {
            text(context, outcome, targetProduct)
        }
    }

    private fun row(context: Context, message: ExchangeMessage, targetProduct: String?): String {
        val base = ExchangeMessageText.twoParts(context, message)
        return if (message == ExchangeMessage.COMMAND_UNAVAILABLE &&
            RemoteDeviceWords.isWindowsProduct(targetProduct)
        ) {
            base + "\n" + context.getString(R.string.external_control_unavailable_windows_signin)
        } else {
            base
        }
    }

    // A clear `not-permitted` is the server refusing a guest account, which item CZ already words (item GE).
    private fun serverRow(reason: String): ExchangeMessage =
        if (reason == RemoteCommandAnswer.REASON_NOT_PERMITTED) {
            ExchangeMessage.NOT_PERMITTED
        } else {
            ExchangeMessage.ofCommand(reason)
        }

    private fun answered(context: Context, answer: RemoteSendOutcome.Answered, targetProduct: String?): String {
        if (answer.status == RemoteCommandAnswer.STATUS_ACCEPTED) {
            proposalMessage(context, answer)?.let { return it }
        }
        val word = context.getString(RemoteCommandLogText.outcomeRes(answer.status, answer.reason))
        val done = answer.status == RemoteCommandAnswer.STATUS_DONE ||
            answer.status == RemoteCommandAnswer.STATUS_ACCEPTED
        return if (done) dataLines(context, word, answer) else refusal(context, answer, targetProduct)
    }

    // Share Manager answers `share add` with `status=accepted` and a closed-set `data.proposal` token because
    // the person on that device still decides whether to share; translate it into plain sentences.
    private fun proposalMessage(context: Context, answer: RemoteSendOutcome.Answered): String? {
        val proposal = answer.data
            ?.get(KEY_PROPOSAL)
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString
            ?.trim()
        val fromMyDevices = context.getString(R.string.add_resource_my_devices)
        val base = when (proposal) {
            PROPOSAL_QUEUED -> context.getString(R.string.external_control_share_proposal_queued, fromMyDevices)
            PROPOSAL_DUPLICATE -> context.getString(R.string.external_control_share_proposal_duplicate)
            PROPOSAL_ALREADY_SHARED ->
                context.getString(R.string.external_control_share_proposal_already_shared, fromMyDevices)
            PROPOSAL_FULL -> context.getString(R.string.external_control_share_proposal_full)
            else -> null
        }
        return base?.let {
            if (answer.truncated) {
                it + "\n" + context.getString(R.string.external_control_answer_truncated)
            } else {
                it
            }
        }
    }

    // A reason without a row of its own is the generic refusal with the word of the answer's status (item GE).
    private fun refusal(context: Context, answer: RemoteSendOutcome.Answered, targetProduct: String?): String {
        val message = ExchangeMessage.ofCommand(answer.reason)
        if (message != ExchangeMessage.REFUSED) return row(context, message, targetProduct)
        return context.getString(
            R.string.external_control_answer_refused,
            context.getString(ExchangeMessageText.what(message)),
            context.getString(RemoteCommandLogText.outcomeRes(answer.status, null)),
        )
    }

    private const val KEY_PROPOSAL = "proposal"
    private const val PROPOSAL_QUEUED = "queued"
    private const val PROPOSAL_DUPLICATE = "duplicate"
    private const val PROPOSAL_ALREADY_SHARED = "already-shared"
    private const val PROPOSAL_FULL = "full"

    private val listArrayKeys = setOf("broadcasts", "shares", "schedules", "items")

    private fun dataLines(context: Context, word: String, answer: RemoteSendOutcome.Answered): String {
        val lines = mutableListOf(word)
        answer.data?.entrySet()?.forEach { (key, value) ->
            if (isListArray(key, value)) return@forEach
            lines += context.getString(R.string.external_control_answer_value, key, plain(value))
        }
        if (answer.truncated) lines += context.getString(R.string.external_control_answer_truncated)
        return lines.joinToString("\n")
    }

    private fun isListArray(key: String, value: JsonElement): Boolean =
        value.isJsonArray || (
            key in listArrayKeys &&
                value.isJsonPrimitive &&
                value.asJsonPrimitive.isString &&
                runCatching { JsonParser.parseString(value.asString).isJsonArray }.getOrDefault(false)
            )

    private fun plain(value: JsonElement): String = if (value.isJsonPrimitive) value.asString else value.toString()
}
