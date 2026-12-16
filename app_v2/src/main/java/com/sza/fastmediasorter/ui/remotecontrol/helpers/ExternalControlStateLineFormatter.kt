package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Formats C1's auto-filled state line from answered `status`, `exchange status`, and `device status`,
 * omitting any refused or unavailable part (WINDOW.md 0.23 section 4 C1).
 */
internal object ExternalControlStateLineFormatter {

    private const val PERCENT_SCALE = 100

    fun format(
        context: Context,
        status: RemoteSendOutcome.Answered?,
        exchangeStatus: RemoteSendOutcome.Answered?,
        deviceStatus: RemoteSendOutcome.Answered?,
    ): String? {
        val parts = mutableListOf<String>()
        if (status?.data?.bool("ready") == true || status?.data?.bool("listening") == true) {
            parts += context.getString(R.string.external_control_state_line_running)
        }
        val devData = deviceStatus?.data
        if (devData != null) {
            addDeviceParts(context, devData, parts)
        }
        if (exchangeStatus?.data?.bool("connected") == true) {
            val host = extractServerHost(exchangeStatus.data.str("server"))
            val exchangePart = if (host != null) {
                context.getString(R.string.external_control_state_line_connected_to, host)
            } else {
                context.getString(R.string.external_control_state_line_exchange)
            }
            parts += if (parts.isEmpty()) {
                exchangePart.replaceFirstChar { it.titlecase(Locale.getDefault()) }
            } else {
                exchangePart
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private fun addDeviceParts(context: Context, data: JsonObject, parts: MutableList<String>) {
        data.int("battery")?.let { battery ->
            val chargeSuffix = if (data.bool("charging") == true) {
                " (${context.getString(R.string.external_control_state_line_charging)})"
            } else {
                ""
            }
            parts += context.getString(R.string.external_control_state_line_battery, battery) + chargeSuffix
        }
        data.bool("screenOn")?.let { on ->
            val res = if (on) {
                R.string.external_control_state_line_screen_on
            } else {
                R.string.external_control_state_line_screen_off
            }
            parts += context.getString(res)
        }
        if (data.bool("locked") == true) {
            parts += context.getString(R.string.external_control_state_line_locked)
        }
        extractVolumePercent(data)?.let { vol ->
            parts += context.getString(R.string.external_control_state_line_volume, vol)
        }
        if (data.bool("keepAwake") == true) {
            parts += context.getString(R.string.external_control_state_line_keep_awake)
        }
    }

    fun extractVolumePercent(deviceStatusData: JsonObject?, volumeData: JsonObject? = null): Int? {
        val direct = volumeData?.let(::readStreamVolumePercent)
        if (direct != null) return direct
        val volumesObj = deviceStatusData?.get("volumes")?.takeIf(JsonElement::isJsonObject)?.asJsonObject
        return volumesObj?.let(::readStreamVolumePercent)
            ?: deviceStatusData?.let(::readStreamVolumePercent)
    }

    fun extractMuted(volumeData: JsonObject?): Boolean? = volumeData?.bool("mute")

    private fun readStreamVolumePercent(obj: JsonObject): Int? {
        val streamObj = obj.get("media")?.takeIf(JsonElement::isJsonObject)?.asJsonObject
            ?: obj.get("master")?.takeIf(JsonElement::isJsonObject)?.asJsonObject
            ?: obj
        val level = streamObj.int("level") ?: return null
        val max = streamObj.int("max")
        return if (max != null && max > 0) {
            ((level.toDouble() / max.toDouble()) * PERCENT_SCALE).roundToInt().coerceIn(0, PERCENT_SCALE)
        } else {
            level.coerceIn(0, PERCENT_SCALE)
        }
    }

    internal fun extractServerHost(server: String?): String? {
        val trimmed = server?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val host = if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx > 0) trimmed.substring(1, closeIdx) else trimmed.removePrefix("[")
        } else if (trimmed.indexOf(':') == trimmed.lastIndexOf(':')) {
            // Zero or one colon: plain host or host:port. Multiple colons without brackets mean bare IPv6.
            trimmed.substringBefore(':')
        } else {
            trimmed
        }
        return host.trim().ifEmpty { null }
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.bool(key: String): Boolean? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

    private fun JsonObject.int(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
}
