package com.sza.fastmediasorter.domain.usecase

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BackupPreference
import com.sza.fastmediasorter.domain.model.SettingsRestoreException
import com.sza.fastmediasorter.domain.model.SettingsRestoreFailure
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.model.SharedSettingValue
import com.sza.fastmediasorter.domain.model.SharedSettingValue.BoolVal
import com.sza.fastmediasorter.domain.model.SharedSettingValue.IntVal
import com.sza.fastmediasorter.domain.model.SharedSettingValue.StringListVal
import com.sza.fastmediasorter.domain.model.SharedSettingValue.StringVal
import com.sza.fastmediasorter.domain.model.SharedSettingsEnvelope
import java.io.StringReader
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Strict UTF-8 / JSON codec for the `sza-settings-backup` 1.0 shared interchange envelope
 * (contract SETTINGS-BACKUP 0.2 rules 1-4, SHARED-KEY-REGISTRY.md sections 1-4).
 */
object SharedSettingsBackupCodec {

    private const val UTF8_BOM_0 = 0xEF.toByte()
    private const val UTF8_BOM_1 = 0xBB.toByte()
    private const val UTF8_BOM_2 = 0xBF.toByte()
    private const val UTF8_BOM_LENGTH = 3
    private const val UTF8_BOM_CHAR = '\uFEFF'

    private const val KEY_FORMAT = "format"
    private const val KEY_VERSION = "version"
    private const val KEY_MAJOR = "major"
    private const val KEY_MINOR = "minor"
    private const val KEY_PRODUCER = "producer"
    private const val KEY_EXPORTED_AT = "exportedAt"
    private const val KEY_EXCLUDED_CATEGORIES = "excludedCategories"
    private const val KEY_SETTINGS = "settings"
    private const val KEY_EXTENSIONS = "extensions"
    private const val KEY_APP_VERSION_NAME = "appVersionName"
    private const val KEY_PREFERENCES = "preferences"
    private const val KEY_PREF_KEY = "key"
    private const val KEY_PREF_TYPE = "type"
    private const val KEY_PREF_VALUE = "value"

    private val KNOWN_TOP_LEVEL_KEYS = setOf(
        KEY_FORMAT,
        KEY_VERSION,
        KEY_PRODUCER,
        KEY_EXPORTED_AT,
        KEY_EXCLUDED_CATEGORIES,
        KEY_SETTINGS,
        KEY_EXTENSIONS
    )

    private val prettyGson = GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()

    fun decodeUtf8Strict(bytes: ByteArray): String {
        if (bytes.size > SharedSettingsKeyRegistry.MAX_BACKUP_BYTES) {
            throw SettingsRestoreException(
                SettingsRestoreFailure.FILE_TOO_LARGE,
                "Backup file is larger than ${SharedSettingsKeyRegistry.MAX_BACKUP_BYTES} bytes"
            )
        }
        val hasBom = bytes.size >= UTF8_BOM_LENGTH &&
            bytes[0] == UTF8_BOM_0 &&
            bytes[1] == UTF8_BOM_1 &&
            bytes[2] == UTF8_BOM_2
        val offset = if (hasBom) UTF8_BOM_LENGTH else 0
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        } catch (e: CharacterCodingException) {
            throw damaged("Backup file is not valid UTF-8", e)
        }
    }

    fun stripLeadingBom(text: String): String =
        if (text.startsWith(UTF8_BOM_CHAR)) text.substring(1) else text

    /**
     * Strict non-lenient JSON walker enforcing object root, [maxDepth] (root = depth 1), duplicate
     * member-name rejection at every nesting level, and no trailing content.
     */
    fun checkStrictJsonBounds(
        json: String,
        maxDepth: Int = SharedSettingsKeyRegistry.MAX_BACKUP_DEPTH
    ) {
        val clean = stripLeadingBom(json)
        runCatching {
            JsonReader(StringReader(clean)).use { reader ->
                reader.isLenient = false
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    failDamaged("Backup root must be a JSON object")
                }
                walkStrict(reader, maxDepth)
                if (reader.peek() != JsonToken.END_DOCUMENT) {
                    failDamaged("Backup file contains trailing JSON content")
                }
            }
        }.onFailure { err ->
            throw err as? SettingsRestoreException ?: damaged("Backup file is not valid JSON", err)
        }
    }

    private fun walkStrict(reader: JsonReader, maxDepth: Int) {
        val openNames = ArrayDeque<MutableSet<String>?>()
        do {
            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    openNames.addLast(hashSetOf())
                }
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    openNames.addLast(null)
                }
                JsonToken.END_OBJECT -> {
                    reader.endObject()
                    openNames.removeLast()
                }
                JsonToken.END_ARRAY -> {
                    reader.endArray()
                    openNames.removeLast()
                }
                JsonToken.NAME -> {
                    val names = openNames.last() ?: failDamaged("Unexpected JSON property name")
                    if (!names.add(reader.nextName())) {
                        failDamaged("Backup file repeats a key")
                    }
                }
                else -> reader.skipValue()
            }
            if (openNames.size > maxDepth) {
                failDamaged("Backup file is nested too deeply")
            }
        } while (openNames.isNotEmpty())
    }

    fun parseEnvelope(root: JsonObject): SharedSettingsEnvelope {
        val format = requireNonEmptyString(root, KEY_FORMAT)
        if (format != SharedSettingsKeyRegistry.FORMAT_ID) {
            throw damaged("Unsupported settings backup format: $format")
        }
        val (major, minor) = parseVersion(root)
        val producer = requireNonEmptyString(root, KEY_PRODUCER)
        val exportedAt = optionalString(root, KEY_EXPORTED_AT)
        val excludedCategories = parseExcludedCategories(root)
        val settingsObj = requireObject(root, KEY_SETTINGS)

        val unknownTopLevelKeys = root.keySet().filter { it !in KNOWN_TOP_LEVEL_KEYS }
        val unknownSettingsKeys = mutableListOf<String>()
        val unsupportedSettingsKeys = mutableListOf<String>()
        val parsedSettings = LinkedHashMap<String, SharedSettingValue>()

        parseSettingsObject(
            settingsObj = settingsObj,
            parsedSettings = parsedSettings,
            unknownSettingsKeys = unknownSettingsKeys,
            unsupportedSettingsKeys = unsupportedSettingsKeys
        )

        val extensionsResult = parseExtensions(root)
        val dryRun = SharedSettingsMapper.applySharedSettings(
            settingsMap = parsedSettings,
            currentSettings = AppSettings.DEFAULTS,
            currentLanguage = "en",
            mode = SettingsRestoreMode.MERGE
        )

        return SharedSettingsEnvelope(
            format = format,
            versionMajor = major,
            versionMinor = minor,
            producer = producer,
            exportedAt = exportedAt,
            excludedCategories = excludedCategories,
            settings = parsedSettings,
            ownExtensionPreferences = extensionsResult.ownPreferences,
            unknownTopLevelKeys = unknownTopLevelKeys,
            unknownSettingsKeys = unknownSettingsKeys,
            unsupportedSettingsKeys = unsupportedSettingsKeys,
            unknownEnumKeys = dryRun.unknownEnumKeys,
            degradedOrClampedKeys = dryRun.degradedOrClampedKeys,
            skippedOtherProductExtensions = extensionsResult.otherProducts,
            skippedOwnExtensionKeys = extensionsResult.skippedOwnKeys
        )
    }

    fun encode(
        settings: AppSettings,
        language: String,
        ownExtensionPreferences: List<BackupPreference>,
        appVersionName: String = "",
        exportedAt: String = currentUtcIso()
    ): String {
        val root = JsonObject()
        root.addProperty(KEY_FORMAT, SharedSettingsKeyRegistry.FORMAT_ID)

        val version = JsonObject().apply {
            addProperty(KEY_MAJOR, SharedSettingsKeyRegistry.WIRE_MAJOR)
            addProperty(KEY_MINOR, SharedSettingsKeyRegistry.WIRE_MINOR)
        }
        root.add(KEY_VERSION, version)
        root.addProperty(KEY_PRODUCER, SharedSettingsKeyRegistry.PRODUCER_FMS_A)
        root.addProperty(KEY_EXPORTED_AT, exportedAt)

        val excludedArray = JsonArray().apply {
            SharedSettingsKeyRegistry.EXCLUDED_CATEGORIES.forEach { add(it) }
        }
        root.add(KEY_EXCLUDED_CATEGORIES, excludedArray)

        val settingsJson = JsonObject()
        SharedSettingsMapper.toSharedSettings(settings, language).forEach { (key, value) ->
            when (value) {
                is BoolVal -> settingsJson.addProperty(key, value.value)
                is IntVal -> settingsJson.addProperty(key, value.value)
                is StringVal -> settingsJson.addProperty(key, value.value)
                is StringListVal -> {
                    val arr = JsonArray().apply { value.value.forEach { add(it) } }
                    settingsJson.add(key, arr)
                }
            }
        }
        root.add(KEY_SETTINGS, settingsJson)

        val allowedExtensions = ownExtensionPreferences
            .filter { SharedSettingsKeyRegistry.isAllowedInFmsAExtension(it.key) }
        if (allowedExtensions.isNotEmpty() || appVersionName.isNotBlank()) {
            val ownExt = JsonObject()
            if (appVersionName.isNotBlank()) {
                ownExt.addProperty(KEY_APP_VERSION_NAME, appVersionName)
            }
            if (allowedExtensions.isNotEmpty()) {
                val prefsArr = JsonArray()
                allowedExtensions.forEach { pref ->
                    prefsArr.add(
                        JsonObject().apply {
                            addProperty(KEY_PREF_KEY, pref.key)
                            addProperty(KEY_PREF_TYPE, pref.type)
                            addProperty(KEY_PREF_VALUE, pref.value)
                        }
                    )
                }
                ownExt.add(KEY_PREFERENCES, prefsArr)
            }
            root.add(KEY_EXTENSIONS, JsonObject().apply { add(SharedSettingsKeyRegistry.PRODUCER_FMS_A, ownExt) })
        }

        return prettyGson.toJson(root)
    }

    private fun parseVersion(root: JsonObject): Pair<Int, Int> {
        val versionObj = requireObject(root, KEY_VERSION)
        val major = requireExactInt(versionObj.get(KEY_MAJOR), "$KEY_VERSION.$KEY_MAJOR")
        val minor = requireExactInt(versionObj.get(KEY_MINOR), "$KEY_VERSION.$KEY_MINOR")
        if (major < 1 || minor < 0) {
            throw damaged("Backup version must have major >= 1 and minor >= 0")
        }
        if (major > SharedSettingsKeyRegistry.WIRE_MAJOR) {
            throw SettingsRestoreException(
                SettingsRestoreFailure.NEWER_VERSION,
                "Backup wire version $major.$minor is newer than supported ${SharedSettingsKeyRegistry.WIRE_MAJOR}.x"
            )
        }
        return major to minor
    }

    private fun parseExcludedCategories(root: JsonObject): List<String> {
        val element = root.get(KEY_EXCLUDED_CATEGORIES) ?: return emptyList()
        if (!element.isJsonArray) {
            throw damaged("excludedCategories must be an array of strings")
        }
        return element.asJsonArray.map { item ->
            val prim = item as? JsonPrimitive
            if (prim == null || !prim.isString) {
                throw damaged("excludedCategories must contain only strings")
            }
            prim.asString
        }
    }

    private fun parseSettingsObject(
        settingsObj: JsonObject,
        parsedSettings: MutableMap<String, SharedSettingValue>,
        unknownSettingsKeys: MutableList<String>,
        unsupportedSettingsKeys: MutableList<String>
    ) {
        for (key in settingsObj.keySet()) {
            val rawValue = settingsObj.get(key)
            val spec = SharedSettingsKeyRegistry.KEYS[key]
            if (spec == null) {
                unknownSettingsKeys.add(key)
                continue
            }
            val typed = parseTypedValue(key, spec.type, rawValue)
            if (spec.supportedByFmsA) {
                parsedSettings[key] = typed
            } else {
                unsupportedSettingsKeys.add(key)
            }
        }
    }

    private fun parseTypedValue(
        key: String,
        type: SharedSettingsKeyRegistry.KeyType,
        element: JsonElement?
    ): SharedSettingValue {
        if (element == null || element.isJsonNull) {
            failDamaged("Setting '$key' has null value")
        }
        return when (type) {
            SharedSettingsKeyRegistry.KeyType.BOOLEAN -> {
                val prim = element as? JsonPrimitive
                if (prim == null || !prim.isBoolean) {
                    failDamaged("Setting '$key' must be a boolean")
                }
                BoolVal(prim.asBoolean)
            }
            SharedSettingsKeyRegistry.KeyType.INTEGER -> IntVal(requireExactInt(element, key))
            SharedSettingsKeyRegistry.KeyType.STRING -> {
                val prim = element as? JsonPrimitive
                if (prim == null || !prim.isString) {
                    failDamaged("Setting '$key' must be a string")
                }
                StringVal(prim.asString)
            }
            SharedSettingsKeyRegistry.KeyType.STRING_ARRAY -> {
                if (!element.isJsonArray) {
                    failDamaged("Setting '$key' must be an array of strings")
                }
                val items = element.asJsonArray.map { item ->
                    val prim = item as? JsonPrimitive
                    if (prim == null || !prim.isString) {
                        failDamaged("Setting '$key' array elements must be strings")
                    }
                    prim.asString
                }
                StringListVal(items)
            }
        }
    }

    private data class ExtensionsParseResult(
        val ownPreferences: List<BackupPreference>,
        val otherProducts: List<String>,
        val skippedOwnKeys: List<String>
    )

    private fun parseExtensions(root: JsonObject): ExtensionsParseResult {
        val extElement = root.get(KEY_EXTENSIONS) ?: return ExtensionsParseResult(emptyList(), emptyList(), emptyList())
        if (!extElement.isJsonObject) {
            throw damaged("extensions must be a JSON object")
        }
        val extObj = extElement.asJsonObject
        val ownPrefs = mutableListOf<BackupPreference>()
        val otherProducts = mutableListOf<String>()
        val skippedOwnKeys = mutableListOf<String>()

        for (productId in extObj.keySet()) {
            val child = extObj.get(productId)
            if (child == null || !child.isJsonObject) {
                throw damaged("extensions.$productId must be a JSON object")
            }
            if (productId == SharedSettingsKeyRegistry.PRODUCER_FMS_A) {
                parseOwnFmsAExtension(child.asJsonObject, ownPrefs, skippedOwnKeys)
            } else {
                otherProducts.add(productId)
            }
        }
        return ExtensionsParseResult(ownPrefs, otherProducts, skippedOwnKeys)
    }

    private fun parseOwnFmsAExtension(
        extObj: JsonObject,
        ownPrefs: MutableList<BackupPreference>,
        skippedOwnKeys: MutableList<String>
    ) {
        extObj.keySet().forEach { key ->
            if (key != KEY_PREFERENCES && key != KEY_APP_VERSION_NAME) {
                skippedOwnKeys.add(key)
            }
        }
        val prefsElem = extObj.get(KEY_PREFERENCES) ?: return
        if (!prefsElem.isJsonArray) return
        prefsElem.asJsonArray.forEach { item ->
            val obj = item as? JsonObject ?: return@forEach
            val key = (obj.get(KEY_PREF_KEY) as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: return@forEach
            val type = (obj.get(KEY_PREF_TYPE) as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: return@forEach
            val value = (obj.get(KEY_PREF_VALUE) as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: return@forEach
            if (SharedSettingsKeyRegistry.isAllowedInFmsAExtension(key)) {
                ownPrefs.add(BackupPreference(key = key, type = type, value = value))
            } else {
                skippedOwnKeys.add(key)
            }
        }
    }

    private fun requireObject(obj: JsonObject, key: String): JsonObject {
        val elem = obj.get(key)
        if (elem == null || !elem.isJsonObject) {
            throw damaged("Missing or invalid object '$key'")
        }
        return elem.asJsonObject
    }

    private fun requireNonEmptyString(obj: JsonObject, key: String): String {
        val prim = obj.get(key) as? JsonPrimitive
        if (prim == null || !prim.isString || prim.asString.isBlank()) {
            throw damaged("Missing or invalid string '$key'")
        }
        return prim.asString
    }

    private fun optionalString(obj: JsonObject, key: String): String {
        val elem = obj.get(key) ?: return ""
        val prim = elem as? JsonPrimitive
        if (prim == null || !prim.isString) {
            throw damaged("Field '$key' must be a string")
        }
        return prim.asString
    }

    private fun requireExactInt(element: JsonElement?, fieldName: String): Int {
        val prim = element as? JsonPrimitive
        if (prim == null || !prim.isNumber) {
            failDamaged("Field '$fieldName' must be an integer")
        }
        return try {
            BigDecimal(prim.asString).intValueExact()
        } catch (e: ArithmeticException) {
            failDamaged("Field '$fieldName' must be an integer", e)
        } catch (e: NumberFormatException) {
            failDamaged("Field '$fieldName' must be an integer", e)
        }
    }

    private fun currentUtcIso(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

    private fun failDamaged(message: String, cause: Throwable? = null): Nothing {
        throw damaged(message, cause)
    }

    private fun damaged(message: String, cause: Throwable? = null): SettingsRestoreException =
        SettingsRestoreException(SettingsRestoreFailure.FILE_DAMAGED, message, cause)
}
