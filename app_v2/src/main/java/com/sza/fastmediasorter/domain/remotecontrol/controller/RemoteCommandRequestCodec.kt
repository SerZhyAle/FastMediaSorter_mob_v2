package com.sza.fastmediasorter.domain.remotecontrol.controller

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.domain.exchange.RemoteCommandAnswerManager
import java.time.Instant
import java.time.temporal.ChronoUnit

/** The controller's side of the clear payloads of REMOTE-CONTROL rule 5 and of its wait (rule 13). */
object RemoteCommandRequestCodec {

    private const val MAX_VERB_TIMEOUT_MS = 600_000L
    private const val CONFIRMATION_ALLOWANCE_MS = 60_000L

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

    /** The verb's own `timeoutMs`, at most 600 s, plus the 60 s a confirmation on the target may take. */
    fun waitMillis(verbTimeoutMs: Long): Long =
        verbTimeoutMs.coerceIn(0L, MAX_VERB_TIMEOUT_MS) + CONFIRMATION_ALLOWANCE_MS

    private fun JsonObject.text(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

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
