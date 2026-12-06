package com.sza.fastmediasorter.data.wear

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.sza.fastmediasorter.domain.model.WatchBatteryReport
import com.sza.fastmediasorter.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.domain.model.WearEventEnvelopeCodec

/**
 * S5265: phone-side codec for the watch's battery telemetry Data Item and its DataStore JSON.
 *
 * Mirrors the watch's `PhoneBatteryReportCodec`: core fields (`percent`, `isCharging`, `timestampMs`)
 * reject invalid packets as null, while optional estimate fields decode to null when absent.
 */
object WatchBatteryReportCodec {

    private const val KEY_PERCENT = "percent"
    private const val KEY_IS_CHARGING = "isCharging"
    private const val KEY_TIMESTAMP_MS = "timestampMs"
    private const val KEY_REMAINING_MILLIS = "remainingMillis"
    private const val KEY_CHARGE_TIME_MILLIS = "chargeTimeMillis"
    private const val KEY_DRAIN_PERCENT_PER_HOUR = "drainPercentPerHour"
    private const val KEY_CURRENT_MICROAMPS = "currentMicroamps"

    private const val PERCENT_MIN = 0
    private const val PERCENT_MAX = 100

    fun decodeEnvelope(
        payload: ByteArray,
        envelopeCodec: WearEventEnvelopeCodec = WearEventEnvelopeCodec()
    ): WatchBatteryReport? {
        val envelope = decodeEnvelopeOrNull(payload, envelopeCodec) ?: return null
        return decode(envelope.data.decodeToString())
    }

    fun decode(json: String): WatchBatteryReport? {
        val obj = parseOrNull(json)?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return reportOf(obj)
    }

    private fun reportOf(obj: JsonObject): WatchBatteryReport? = obj.number(KEY_PERCENT)
        ?.toInt()
        ?.takeIf { it in PERCENT_MIN..PERCENT_MAX }
        ?.let { percent ->
            obj.primitive(KEY_IS_CHARGING)?.takeIf { it.isBoolean }?.asBoolean?.let { isCharging ->
                obj.number(KEY_TIMESTAMP_MS)?.toLong()?.let { timestampMs ->
                    WatchBatteryReport(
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

    fun encode(report: WatchBatteryReport): String {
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
