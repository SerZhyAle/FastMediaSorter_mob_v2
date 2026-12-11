package com.sza.fastmediasorter.domain.remotecontrol.controller

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.domain.exchange.RemoteCommandAnswerManager
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

/** The controller's side of the clear payloads of REMOTE-CONTROL rule 5 and of its wait (rules 13 and 22). */
object RemoteCommandRequestCodec {

    private const val MAX_VERB_TIMEOUT_MS = 600_000L
    private const val CONFIRMATION_ALLOWANCE_MS = 60_000L
    private const val POWER_MIN_WAIT_SECONDS = 15L
    private const val POWER_MAX_WAIT_SECONDS = 600L
    private const val POWER_CONSENT_ALLOWANCE_SECONDS = 60L
    private const val POWER_EXECUTION_MARGIN_SECONDS = 30L
    private const val ARG_DELAY_SECONDS = "delay-seconds"
    private const val ARG_DELAY_SECONDS_CAMEL = "delaySeconds"

    /** The request of rule 5; null when it would pass the 65536-byte bound. */
    fun payload(verb: String, args: JsonObject, nowMillis: Long): JsonObject? {
        val payload = JsonObject().apply {
            addProperty(KEY_VERSION, RemoteCommandAnswerManager.PAYLOAD_VERSION)
            addProperty(KEY_VERB, verb)
            add(KEY_ARGS, args)
            addProperty(KEY_ISSUED_AT, Instant.ofEpochMilli(nowMillis).truncatedTo(ChronoUnit.SECONDS).toString())
            addProperty(KEY_TTL_SECONDS, RemoteCommandAnswerManager.DEFAULT_TTL_SECONDS)
        }
        return payload.takeIf { E2eBytes.utf8(it.toString()).size <= RemoteCommandAnswerManager.MAX_PAYLOAD_BYTES }
    }

    /** The answer of rule 5; null when it carries no status, which leaves nothing to show. */
    fun answer(payload: JsonObject): RemoteSendOutcome.Answered? {
        val status = payload.text(KEY_STATUS) ?: return null
        return RemoteSendOutcome.Answered(
            status = status,
            exit = payload.get(KEY_EXIT)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0,
            reason = payload.text(KEY_REASON),
            data = payload.get(KEY_DATA)?.takeIf(JsonElement::isJsonObject)?.asJsonObject,
            truncated = payload.get(KEY_TRUNCATED)?.let { it.isJsonPrimitive && it.asString == "true" } == true,
        )
    }

    /** Rule 22: inclusive effective wait for a `device-power` verb (`max(15, delaySeconds)`, 15 to 600 s). */
    fun powerEffectiveWaitSeconds(args: JsonObject): Long {
        val raw = args.wholeNumber(ARG_DELAY_SECONDS) ?: args.wholeNumber(ARG_DELAY_SECONDS_CAMEL) ?: 0L
        return raw.coerceIn(POWER_MIN_WAIT_SECONDS, POWER_MAX_WAIT_SECONDS)
    }

    /**
     * Rule 13: for an ordinary verb, `timeoutMs` (at most 600 s) plus 60 s of possible confirmation; for a
     * `device-power` verb, `effectiveWait` (rule 22) plus 60 s of possible consent plus 30 s of execution and
     * observation margin (105 to 690 s).
     */
    fun waitMillis(
        verbTimeoutMs: Long,
        riskClass: RemoteRiskClass? = null,
        args: JsonObject = JsonObject(),
    ): Long = if (riskClass == RemoteRiskClass.DEVICE_POWER) {
        TimeUnit.SECONDS.toMillis(
            powerEffectiveWaitSeconds(args) + POWER_CONSENT_ALLOWANCE_SECONDS + POWER_EXECUTION_MARGIN_SECONDS,
        )
    } else {
        verbTimeoutMs.coerceIn(0L, MAX_VERB_TIMEOUT_MS) + CONFIRMATION_ALLOWANCE_MS
    }

    private fun JsonObject.text(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.wholeNumber(key: String): Long? {
        val primitive = get(key)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive ?: return null
        return when {
            primitive.isNumber -> primitive.asLong
            primitive.isString -> primitive.asString.trim().toLongOrNull()
            else -> null
        }
    }

    private const val KEY_VERSION = "v"
    private const val KEY_VERB = "verb"
    private const val KEY_ARGS = "args"
    private const val KEY_ISSUED_AT = "issuedAt"
    private const val KEY_TTL_SECONDS = "ttlSeconds"
    private const val KEY_STATUS = "status"
    private const val KEY_EXIT = "exit"
    private const val KEY_REASON = "reason"
    private const val KEY_DATA = "data"
    private const val KEY_TRUNCATED = "truncated"
}
