package com.sza.fastmediasorter.domain.remotecontrol.controller

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbManifest

/**
 * Reads the `data` of a target's `commands` answer: the APP-COMMANDS manifest object (rule 18), whose entries the
 * controller offers as the target's own verbs (REMOTE-CONTROL rule 14). Another program's manifest may carry members
 * this build does not know; they are ignored, and an entry that cannot be named is skipped rather than failing all.
 */
object RemoteManifestParser {

    const val DEFAULT_TIMEOUT_MS = 30_000L

    fun parse(data: JsonObject?): List<RemoteTargetVerb> = parseManifest(data).verbs

    fun parseManifest(data: JsonObject?): RemoteTargetManifest = RemoteTargetManifest(
        cliVersion = data?.text(KEY_CLI_VERSION)?.takeIf(String::isNotBlank),
        verbs = data?.objects(KEY_COMMANDS).orEmpty().mapNotNull(::verb),
    )

    // Only entries marked `remote` can be asked for (rule 7); a conforming target lists no other.
    private fun verb(entry: JsonObject): RemoteTargetVerb? {
        val name = entry.text(KEY_NAME)?.takeIf(String::isNotBlank)
        val remote = entry.get(KEY_REMOTE)?.takeIf { it.isJsonObject }?.asJsonObject
        if (name == null || remote == null) return null
        val access = remote.text(KEY_ACCESS)?.let { wire ->
            RemoteAccessLevel.entries.firstOrNull { it.wire == wire }
        }
        return RemoteTargetVerb(
            name = name,
            summary = entry.text(KEY_SUMMARY)?.takeIf(String::isNotBlank) ?: name,
            risk = entry.text(KEY_RISK).orEmpty(),
            args = entry.objects(KEY_ARGS)
                .mapNotNull(::arg)
                .filterNot { it.name in RemoteVerbManifest.LOCAL_ONLY_OPTIONS },
            timeoutMs = entry.wholeNumber(KEY_TIMEOUT)?.takeIf { it > 0 } ?: DEFAULT_TIMEOUT_MS,
            returns = remote.text(KEY_RETURNS)?.takeIf(String::isNotBlank)
                ?: entry.text(KEY_RETURNS)?.takeIf(String::isNotBlank),
            remoteTitle = remote.text(KEY_TITLE)?.takeIf(String::isNotBlank),
            access = access,
        )
    }

    private fun arg(entry: JsonObject): RemoteTargetArg? {
        val name = entry.text(KEY_NAME)?.takeIf(String::isNotBlank) ?: return null
        return RemoteTargetArg(
            name = name,
            kind = entry.text(KEY_KIND).orEmpty(),
            required = entry.get(KEY_REQUIRED)?.let { it.isJsonPrimitive && it.asString == "true" } == true,
            default = entry.get(KEY_DEFAULT)?.takeIf(JsonElement::isJsonPrimitive)?.asString,
            values = entry.get(KEY_VALUES)?.takeIf(JsonElement::isJsonArray)?.asJsonArray
                ?.mapNotNull { value -> value.takeIf(JsonElement::isJsonPrimitive)?.asString }
                .orEmpty(),
            description = entry.text(KEY_DESCRIPTION).orEmpty(),
            title = entry.text(KEY_TITLE)?.takeIf(String::isNotBlank),
        )
    }

    private fun JsonObject.objects(key: String): List<JsonObject> =
        get(key)?.takeIf(JsonElement::isJsonArray)?.asJsonArray
            ?.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }
            .orEmpty()

    private fun JsonObject.text(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.wholeNumber(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

    private const val KEY_CLI_VERSION = "cliVersion"
    private const val KEY_COMMANDS = "commands"
    private const val KEY_NAME = "name"
    private const val KEY_SUMMARY = "summary"
    private const val KEY_RISK = "risk"
    private const val KEY_REMOTE = "remote"
    private const val KEY_ACCESS = "access"
    private const val KEY_TITLE = "title"
    private const val KEY_ARGS = "args"
    private const val KEY_KIND = "kind"
    private const val KEY_REQUIRED = "required"
    private const val KEY_DEFAULT = "default"
    private const val KEY_VALUES = "values"
    private const val KEY_DESCRIPTION = "description"
    private const val KEY_TIMEOUT = "timeoutMs"
    private const val KEY_RETURNS = "returns"
}
