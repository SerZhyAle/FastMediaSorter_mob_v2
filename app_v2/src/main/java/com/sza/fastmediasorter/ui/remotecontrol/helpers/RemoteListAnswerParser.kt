package com.sza.fastmediasorter.ui.remotecontrol.helpers

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetArg
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb

internal data class RemoteListRowItem(
    val id: String,
    val numericId: Long?,
    val label: String,
    val actionTarget: String,
)

/** Parses `broadcast list`, `share list`, and `schedule list` answers into C2 row models and action payloads. */
internal object RemoteListAnswerParser {

    fun parseRows(listVerbName: String, data: JsonObject?): List<RemoteListRowItem> {
        if (data == null) return emptyList()
        return when (listVerbName) {
            "broadcast list" -> arrayItems(data, "broadcasts").map(::broadcastItem)
            "share list" -> arrayItems(data, "shares").map(::shareItem)
            "schedule list" -> arrayItems(data, "schedules").map(::scheduleItem)
            else -> emptyList()
        }
    }

    fun buildRowActionArgs(actionVerb: RemoteTargetVerb, item: RemoteListRowItem): JsonObject {
        val arg = actionVerb.args.firstOrNull { it.required } ?: actionVerb.args.firstOrNull()
        return JsonObject().apply {
            if (arg != null) {
                if (arg.kind == RemoteTargetArg.KIND_INT && item.numericId != null) {
                    addProperty(arg.name, item.numericId)
                } else {
                    addProperty(arg.name, item.actionTarget)
                }
            }
        }
    }

    private fun broadcastItem(obj: JsonObject): RemoteListRowItem {
        val id = obj.str("id").orEmpty()
        val title = obj.str("title")?.takeIf(String::isNotBlank)
        val mode = obj.str("mode")?.takeIf(String::isNotBlank)
        val label = listOfNotNull(title ?: id.takeIf(String::isNotBlank), mode).joinToString(" - ")
        return RemoteListRowItem(
            id = id,
            numericId = id.toLongOrNull(),
            label = label.ifEmpty { id },
            actionTarget = id,
        )
    }

    private fun shareItem(obj: JsonObject): RemoteListRowItem {
        val name = obj.str("name")?.takeIf(String::isNotBlank)
        val folder = obj.str("folder")?.takeIf(String::isNotBlank)
        val uri = obj.str("uri")?.takeIf(String::isNotBlank)
        val state = obj.str("state")?.takeIf(String::isNotBlank)
        val target = name ?: folder ?: uri.orEmpty()
        val label = listOfNotNull(target.takeIf(String::isNotBlank), state).joinToString(" - ")
        return RemoteListRowItem(
            id = target,
            numericId = null,
            label = label,
            actionTarget = target,
        )
    }

    private fun scheduleItem(obj: JsonObject): RemoteListRowItem {
        val numId = obj.num("id")
        val id = numId?.toString() ?: obj.str("id").orEmpty()
        val type = obj.str("type")?.takeIf(String::isNotBlank)
        val source = obj.str("source")?.takeIf(String::isNotBlank)
        val target = obj.str("target")?.takeIf(String::isNotBlank)
        val route = listOfNotNull(source, target).joinToString(" -> ")
        val startTime = obj.str("startTime")?.takeIf(String::isNotBlank)
        val label = listOfNotNull(
            type,
            route.takeIf(String::isNotBlank),
            startTime,
        ).joinToString(" - ").ifEmpty { "#$id" }
        return RemoteListRowItem(
            id = id,
            numericId = numId ?: id.toLongOrNull(),
            label = label,
            actionTarget = id,
        )
    }

    private fun arrayItems(data: JsonObject, primaryKey: String): List<JsonObject> {
        val element = data.get(primaryKey) ?: data.get("items") ?: return emptyList()
        val jsonArray: JsonArray? = when {
            element.isJsonArray -> element.asJsonArray
            element.isJsonPrimitive && element.asJsonPrimitive.isString -> runCatching {
                JsonParser.parseString(element.asString).takeIf(JsonElement::isJsonArray)?.asJsonArray
            }.getOrNull()
            else -> null
        }
        return jsonArray?.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }.orEmpty()
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean }?.asString

    private fun JsonObject.num(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
}
