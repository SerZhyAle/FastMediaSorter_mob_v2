package com.sza.fastmediasorter.wear.data.wear

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.sza.fastmediasorter.wear.domain.model.PhoneBatteryReport
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelopeCodec

/**
 * S3764 / S5265: the watch's copy of the phone battery wire keys, and the only reader of them.
 *
 * The two modules share no artifact, so these key names are the whole contract with the phone's
 * publisher. Required core fields (`percent`, `isCharging`, `timestampMs`) refuse the packet when
 * missing or out of range; optional runtime estimate fields decode to null when absent so older
 * 3-key publishers stay compatible.
 */
object PhoneBatteryReportCodec {

    private const val KEY_PERCENT = "percent"
    private const val KEY_IS_CHARGING = "isCharging"
    private const val KEY_TIMESTAMP_MS = "timestampMs"
    private const val KEY_REMAINING_MILLIS = "remainingMillis"
    private const val KEY_CHARGE_TIME_MILLIS = "chargeTimeMillis"
    private const val KEY_DRAIN_PERCENT_PER_HOUR = "drainPercentPerHour"
    private const val KEY_CURRENT_MICROAMPS = "currentMicroamps"

    private const val PERCENT_MIN = 0
    private const val PERCENT_MAX = 100

    /** The Data Item's `payload` bytes: an event envelope around the report JSON. Null when unreadable. */
    fun decodeEnvelope(
        payload: ByteArray,
        envelopeCodec: WearEventEnvelopeCodec = WearEventEnvelopeCodec()
    ): PhoneBatteryReport? {
        val envelope = decodeEnvelopeOrNull(payload, envelopeCodec) ?: return null
        return decode(envelope.data.decodeToString())
    }

    /** One report JSON object. Null when not a JSON object or any core field is missing or out of range. */
    fun decode(json: String): PhoneBatteryReport? {
        val obj = parseOrNull(json)?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return reportOf(obj)
    }

    private fun reportOf(obj: JsonObject): PhoneBatteryReport? = obj.number(KEY_PERCENT)
        ?.toInt()
        ?.takeIf { it in PERCENT_MIN..PERCENT_MAX }
        ?.let { percent ->
            obj.primitive(KEY_IS_CHARGING)?.takeIf { it.isBoolean }?.asBoolean?.let { isCharging ->
                obj.number(KEY_TIMESTAMP_MS)?.toLong()?.let { timestampMs ->
                    PhoneBatteryReport(
                        percent = percent,
                        isCharging = isCharging,
                        timestampMs = timestampMs,
                        remainingMillis = obj.number(KEY_REMAINING_MILLIS)?.toLong()?.takeIf { it > 0L },
                        chargeTimeMillis = obj.number(KEY_CHARGE_TIME_MILLIS)?.toLong()?.takeIf { it > 0L },
                        drainPercentPerHour = obj.number(KEY_DRAIN_PERCENT_PER_HOUR)?.toDouble()
                            ?.takeIf { it.isFinite() && it > 0.0 },
                        currentMicroamps = obj.number(KEY_CURRENT_MICROAMPS)?.toInt()
                    )
                }
            }
        }

    /** The stored form: the same keys the phone sends, so one reader serves the wire and the store. */
    fun encode(report: PhoneBatteryReport): String {
        val obj = JsonObject().apply {
            addProperty(KEY_PERCENT, report.percent)
            addProperty(KEY_IS_CHARGING, report.isCharging)
            addProperty(KEY_TIMESTAMP_MS, report.timestampMs)
            report.remainingMillis?.let { addProperty(KEY_REMAINING_MILLIS, it) }
            report.chargeTimeMillis?.let { addProperty(KEY_CHARGE_TIME_MILLIS, it) }
            report.drainPercentPerHour?.let { addProperty(KEY_DRAIN_PERCENT_PER_HOUR, it) }
            report.currentMicroamps?.let { addProperty(KEY_CURRENT_MICROAMPS, it) }
        }
        return obj.toString()
    }

    private fun decodeEnvelopeOrNull(payload: ByteArray, envelopeCodec: WearEventEnvelopeCodec): WearEventEnvelope? {
        if (parseOrNull(payload.decodeToString())?.isJsonObject != true) return null
        return try {
            envelopeCodec.decode(payload)
        } catch (expected: IllegalArgumentException) {
            null
        } catch (expected: UnsupportedOperationException) {
            null
        }
    }

    private fun parseOrNull(json: String): JsonElement? = try {
        JsonParser.parseString(json)
    } catch (expected: JsonParseException) {
        null
    }

    private fun JsonObject.primitive(key: String): JsonPrimitive? =
        get(key)?.takeUnless(JsonElement::isJsonNull)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive

    private fun JsonObject.number(key: String): Number? =
        primitive(key)?.takeIf { it.isNumber }?.asNumber
}
