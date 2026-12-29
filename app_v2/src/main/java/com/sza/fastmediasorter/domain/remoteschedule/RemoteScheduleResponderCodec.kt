package com.sza.fastmediasorter.domain.remoteschedule

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.sza.fastmediasorter.domain.model.FileTypeFlags
import com.sza.fastmediasorter.domain.model.ScheduledFileConditions
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.TimeFilter
import java.util.LinkedHashSet
import kotlin.math.floor

/** Parsed location inside a remote `save` definition (`DEVICE-EXCHANGE` 1.15 item `FS`). */
data class ParsedScheduleLocation(
    val deviceId: String,
    val resourceId: String,
)

/** Parsed optional time-of-day member (`DEVICE-EXCHANGE` 1.15 item `FS`). */
data class ParsedScheduleAt(
    val hour: Int,
    val minute: Int,
)

/** Parsed `conditions` patch; each present field replaces the corresponding property. */
data class ParsedScheduleConditions(
    val nameMask: String? = null,
    val hasNameMask: Boolean = false,
    val minAgeHours: Int? = null,
    val hasMinAgeHours: Boolean = false,
    val maxAgeHours: Int? = null,
    val hasMaxAgeHours: Boolean = false,
    val minSizeBytes: Long? = null,
    val hasMinSizeBytes: Boolean = false,
    val maxSizeBytes: Long? = null,
    val hasMaxSizeBytes: Boolean = false,
) {
    fun mergeOnto(base: ScheduledFileConditions): ScheduledFileConditions = ScheduledFileConditions(
        nameMask = if (hasNameMask) nameMask else base.nameMask,
        minAgeHours = if (hasMinAgeHours) minAgeHours else base.minAgeHours,
        maxAgeHours = if (hasMaxAgeHours) maxAgeHours else base.maxAgeHours,
        minSizeBytes = if (hasMinSizeBytes) minSizeBytes else base.minSizeBytes,
        maxSizeBytes = if (hasMaxSizeBytes) maxSizeBytes else base.maxSizeBytes,
    )
}

/** Parsed `save` definition members; absent properties keep existing values on update or use defaults on create. */
data class ParsedScheduleDefinition(
    val enabled: Boolean? = null,
    val action: ScheduledOpType? = null,
    val source: ParsedScheduleLocation? = null,
    val destination: ParsedScheduleLocation? = null,
    val fileTypeMask: Int? = null,
    val timeFilter: TimeFilter? = null,
    val conditions: ParsedScheduleConditions? = null,
    val at: ParsedScheduleAt? = null,
    val intervalMinutes: Int? = null,
    val overwrite: Boolean? = null,
    val hasConflict: Boolean = false,
)

/** Validated incoming `schedule-request` payload. */
sealed interface ParsedScheduleRequest {
    data object Places : ParsedScheduleRequest
    data object ListOperations : ParsedScheduleRequest
    data class Save(val operationId: String?, val definition: ParsedScheduleDefinition) : ParsedScheduleRequest
    data class Delete(val operationId: String) : ParsedScheduleRequest
    data class Run(val operationId: String) : ParsedScheduleRequest
    data class History(val operationId: String, val limit: Int) : ParsedScheduleRequest
}

/** Result of parsing an incoming sealed `schedule-request` JSON object. */
sealed interface ScheduleParseResult {
    data class Valid(val request: ParsedScheduleRequest) : ScheduleParseResult
    data class Refused(val reason: String, val member: String? = null) : ScheduleParseResult
}

/**
 * Strict request parser and bounded response encoder for the phone `schedule-v1` responder
 * (`DEVICE-EXCHANGE` 1.15 items `FR` and `FS`). Unknown or unsupported members are never ignored:
 * every unknown key or unsupported feature produces `unsupported` naming `member`.
 */
object RemoteScheduleResponderCodec {

    const val PROTOCOL_VERSION = 1
    const val MAX_PLACES = 200
    const val MAX_OPERATIONS = 100
    const val MAX_CLEAR_PAYLOAD_BYTES = 65_536
    const val DEFAULT_HISTORY_LIMIT = 20
    const val MIN_HISTORY_LIMIT = 1
    const val MAX_HISTORY_LIMIT = 50
    const val MIN_INTERVAL_MINUTES = 15
    const val MAX_INTERVAL_MINUTES = 86_400
    const val MAX_NAME_LENGTH = 80
    const val MAX_HOUR = 23
    const val MAX_MINUTE = 59

    const val REASON_NOT_PERMITTED = "not-permitted"
    const val REASON_DECLINED = "declined"
    const val REASON_UNSUPPORTED = "unsupported"
    const val REASON_INVALID_PAYLOAD = "invalid-payload"
    const val REASON_NOT_FOUND = "not-found"
    const val REASON_PIN_REQUIRED = "pin-required"

    private val OPERATION_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

    fun isValidOperationId(value: String?): Boolean = value != null && OPERATION_ID_PATTERN.matches(value)

    fun parseRequest(payload: JsonObject): ScheduleParseResult = ScheduleRequestParser.parse(payload)

    fun encodeRefused(reason: String, member: String? = null): JsonObject =
        ScheduleResponseEncoder.encodeRefused(reason, member)

    fun encodePlacesOk(places: List<RemoteSchedulePlace>): JsonObject =
        ScheduleResponseEncoder.encodePlacesOk(places)

    fun encodeListOk(operations: List<RemoteScheduleOperation>): JsonObject =
        ScheduleResponseEncoder.encodeListOk(operations)

    fun encodeSaveOk(operationId: String, operation: RemoteScheduleOperation): JsonObject =
        ScheduleResponseEncoder.encodeSaveOk(operationId, operation)

    fun encodeDeleteOk(): JsonObject = ScheduleResponseEncoder.encodeDeleteOk()

    fun encodeRunOk(started: Boolean): JsonObject = ScheduleResponseEncoder.encodeRunOk(started)

    fun encodeHistoryOk(runs: List<RemoteScheduleRun>, hasMore: Boolean): JsonObject =
        ScheduleResponseEncoder.encodeHistoryOk(runs, hasMore)

    fun fitsSizeLimit(payload: JsonObject): Boolean =
        payload.toString().toByteArray(Charsets.UTF_8).size <= MAX_CLEAR_PAYLOAD_BYTES
}

private object ScheduleKeys {
    const val VERB_PLACES = "places"
    const val VERB_LIST = "list"
    const val VERB_SAVE = "save"
    const val VERB_DELETE = "delete"
    const val VERB_RUN = "run"
    const val VERB_HISTORY = "history"

    const val OUTCOME_OK = "ok"
    const val OUTCOME_REFUSED = "refused"
    const val LOCAL_KIND = "local"
    const val ALL_FILE_TYPES = "all"

    const val V = "v"
    const val VERB = "verb"
    const val OUTCOME = "outcome"
    const val REASON = "reason"
    const val MEMBER = "member"
    const val PLACES = "places"
    const val OPERATIONS = "operations"
    const val OPERATION_ID = "operationId"
    const val OPERATION = "operation"
    const val DEFINITION = "definition"
    const val STATE = "state"
    const val STARTED = "started"
    const val RUNS = "runs"
    const val LIMIT = "limit"
    const val TRUNCATED = "truncated"

    const val DEVICE_ID = "deviceId"
    const val RESOURCE_ID = "resourceId"
    const val PATH = "path"
    const val KIND = "kind"
    const val LABEL = "label"
    const val NAME = "name"
    const val READ_ONLY = "readOnly"

    const val ENABLED = "enabled"
    const val ACTION = "action"
    const val SOURCE = "source"
    const val DESTINATION = "destination"
    const val FILE_TYPES = "fileTypes"
    const val TIME_FILTER = "timeFilter"
    const val CONDITIONS = "conditions"
    const val AT = "at"
    const val HOUR = "hour"
    const val MINUTE = "minute"
    const val INTERVAL_MINUTES = "intervalMinutes"
    const val CONFLICT = "conflict"
    const val DELETE_ORIGINALS = "deleteOriginalsAfterVerify"
    const val KEEP_COUNT = "keepCount"
    const val SEALED = "sealed"

    const val NAME_MASK = "nameMask"
    const val EXCLUDE_MASK = "excludeMask"
    const val MIN_AGE_HOURS = "minAgeHours"
    const val MAX_AGE_HOURS = "maxAgeHours"
    const val MIN_SIZE_BYTES = "minSizeBytes"
    const val MAX_SIZE_BYTES = "maxSizeBytes"
    const val INCLUDE_HIDDEN = "includeHidden"

    const val LAST_RUN_AT = "lastRunAt"
    const val LAST_SUCCESS_AT = "lastSuccessAt"
    const val NEXT_RUN_AT = "nextRunAt"
    const val LAST_OUTCOME = "lastOutcome"
    const val LAST_FILE_COUNT = "lastFileCount"
    const val LAST_FAILED_COUNT = "lastFailedCount"
    const val RUNNING = "running"
    const val HALT = "halt"
    const val HALT_REASON = "haltReason"

    const val STARTED_AT = "startedAt"
    const val FINISHED_AT = "finishedAt"
    const val TRIGGER = "trigger"
    const val FILES = "files"
    const val FAILED = "failed"
}

@Suppress("TooManyFunctions")
private object ScheduleRequestParser {

    private val TOP_KEYS_NO_ARGS = setOf(ScheduleKeys.V, ScheduleKeys.VERB)
    private val TOP_KEYS_OP_ID = setOf(ScheduleKeys.V, ScheduleKeys.VERB, ScheduleKeys.OPERATION_ID)
    private val TOP_KEYS_SAVE = setOf(
        ScheduleKeys.V,
        ScheduleKeys.VERB,
        ScheduleKeys.OPERATION_ID,
        ScheduleKeys.DEFINITION,
    )
    private val TOP_KEYS_HISTORY = setOf(
        ScheduleKeys.V,
        ScheduleKeys.VERB,
        ScheduleKeys.OPERATION_ID,
        ScheduleKeys.LIMIT,
    )
    private val LOCATION_KEYS = setOf(ScheduleKeys.DEVICE_ID, ScheduleKeys.RESOURCE_ID, ScheduleKeys.PATH)
    private val AT_KEYS = setOf(ScheduleKeys.HOUR, ScheduleKeys.MINUTE)
    private val SUPPORTED_FILE_TYPES = mapOf(
        "images" to FileTypeFlags.IMAGES,
        "audio" to FileTypeFlags.AUDIO,
        "video" to FileTypeFlags.VIDEO,
        "documents" to FileTypeFlags.DOCUMENTS,
    )

    fun parse(payload: JsonObject): ScheduleParseResult {
        val version = payload.wholeInt(ScheduleKeys.V)
        val verb = payload.get(ScheduleKeys.VERB)?.asStringOrNull()
        return when {
            version == null -> refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, ScheduleKeys.V)
            version != RemoteScheduleResponderCodec.PROTOCOL_VERSION ->
                refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, ScheduleKeys.V)
            verb == null -> refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, ScheduleKeys.VERB)
            else -> parseVerb(verb, payload)
        }
    }

    private fun parseVerb(verb: String, payload: JsonObject): ScheduleParseResult = when (verb) {
        ScheduleKeys.VERB_PLACES -> parseNoArgVerb(payload, ParsedScheduleRequest.Places)
        ScheduleKeys.VERB_LIST -> parseNoArgVerb(payload, ParsedScheduleRequest.ListOperations)
        ScheduleKeys.VERB_DELETE -> parseIdVerb(payload, ParsedScheduleRequest::Delete)
        ScheduleKeys.VERB_RUN -> parseIdVerb(payload, ParsedScheduleRequest::Run)
        ScheduleKeys.VERB_HISTORY -> parseHistoryVerb(payload)
        ScheduleKeys.VERB_SAVE -> parseSaveVerb(payload)
        else -> refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, ScheduleKeys.VERB)
    }

    private fun parseNoArgVerb(payload: JsonObject, req: ParsedScheduleRequest): ScheduleParseResult =
        rejectUnknownKeys(payload, TOP_KEYS_NO_ARGS) ?: ScheduleParseResult.Valid(req)

    private fun parseIdVerb(
        payload: JsonObject,
        build: (String) -> ParsedScheduleRequest,
    ): ScheduleParseResult {
        val unknown = rejectUnknownKeys(payload, TOP_KEYS_OP_ID)
        val opId = payload.str(ScheduleKeys.OPERATION_ID)
            ?.takeIf(RemoteScheduleResponderCodec::isValidOperationId)
        return when {
            unknown != null -> unknown
            opId == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, ScheduleKeys.OPERATION_ID)
            else -> ScheduleParseResult.Valid(build(opId))
        }
    }

    private fun parseHistoryVerb(payload: JsonObject): ScheduleParseResult {
        val unknown = rejectUnknownKeys(payload, TOP_KEYS_HISTORY)
        val opId = payload.str(ScheduleKeys.OPERATION_ID)
            ?.takeIf(RemoteScheduleResponderCodec::isValidOperationId)
        val hasLimit = payload.has(ScheduleKeys.LIMIT)
        val limit = if (hasLimit) {
            payload.wholeInt(ScheduleKeys.LIMIT)?.takeIf {
                it in RemoteScheduleResponderCodec.MIN_HISTORY_LIMIT..RemoteScheduleResponderCodec.MAX_HISTORY_LIMIT
            }
        } else {
            RemoteScheduleResponderCodec.DEFAULT_HISTORY_LIMIT
        }
        return when {
            unknown != null -> unknown
            opId == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, ScheduleKeys.OPERATION_ID)
            limit == null -> refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, ScheduleKeys.LIMIT)
            else -> ScheduleParseResult.Valid(ParsedScheduleRequest.History(opId, limit))
        }
    }

    private fun parseSaveVerb(payload: JsonObject): ScheduleParseResult {
        val unknown = rejectUnknownKeys(payload, TOP_KEYS_SAVE)
        val hasOpId = payload.has(ScheduleKeys.OPERATION_ID)
        val opId = payload.str(ScheduleKeys.OPERATION_ID)
            ?.takeIf(RemoteScheduleResponderCodec::isValidOperationId)
        val defObj = payload.obj(ScheduleKeys.DEFINITION)
        return when {
            unknown != null -> unknown
            hasOpId && opId == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, ScheduleKeys.OPERATION_ID)
            defObj == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, ScheduleKeys.DEFINITION)
            opId != null && defObj.size() == 0 ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, ScheduleKeys.DEFINITION)
            else -> parseDefinition(defObj, isCreate = opId == null, operationId = opId)
        }
    }

    private fun parseDefinition(
        defObj: JsonObject,
        isCreate: Boolean,
        operationId: String?,
    ): ScheduleParseResult {
        val state = DefinitionParseState()
        var firstError: ScheduleParseResult.Refused? = null
        for (key in defObj.keySet()) {
            firstError = parseDefinitionMember(key, defObj.get(key), state)
            if (firstError != null) break
        }
        val crossError = firstError ?: if (isCreate) {
            validateCreateRequirements(state)
        } else {
            validateUpdateRequirements(state)
        }
        return crossError ?: ScheduleParseResult.Valid(
            ParsedScheduleRequest.Save(operationId, state.toDefinition()),
        )
    }

    private fun validateUpdateRequirements(state: DefinitionParseState): ScheduleParseResult.Refused? {
        if (state.action != ScheduledOpType.DELETE) return null
        return when {
            state.destination != null -> refuse(
                RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD,
                "${ScheduleKeys.DEFINITION}.${ScheduleKeys.DESTINATION}",
            )
            state.hasConflict -> refuse(
                RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD,
                "${ScheduleKeys.DEFINITION}.${ScheduleKeys.CONFLICT}",
            )
            else -> null
        }
    }

    private fun parseDefinitionMember(
        key: String,
        value: JsonElement,
        state: DefinitionParseState,
    ): ScheduleParseResult.Refused? {
        val memberPath = "${ScheduleKeys.DEFINITION}.$key"
        return when (key) {
            ScheduleKeys.NAME -> parseNameMember(value, memberPath)
            ScheduleKeys.ENABLED -> parseBooleanMember(value, memberPath) { state.enabled = it }
            ScheduleKeys.ACTION -> parseActionMember(value, memberPath) { state.action = it }
            ScheduleKeys.SOURCE -> parseLocationMember(value, memberPath) { state.source = it }
            ScheduleKeys.DESTINATION -> parseLocationMember(value, memberPath) { state.destination = it }
            ScheduleKeys.FILE_TYPES -> parseFileTypesMember(value, memberPath) { state.fileTypeMask = it }
            ScheduleKeys.TIME_FILTER -> parseTimeFilterMember(value, memberPath) { state.timeFilter = it }
            ScheduleKeys.CONDITIONS -> parseConditionsMember(value, memberPath) { state.conditions = it }
            ScheduleKeys.AT -> parseAtMember(value, memberPath) { state.at = it }
            ScheduleKeys.INTERVAL_MINUTES -> parseIntervalMember(value, memberPath) { state.intervalMinutes = it }
            ScheduleKeys.CONFLICT -> parseConflictMember(value, memberPath) {
                state.overwrite = it
                state.hasConflict = true
            }
            ScheduleKeys.DELETE_ORIGINALS,
            ScheduleKeys.KEEP_COUNT,
            ScheduleKeys.SEALED,
            -> refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, memberPath)
            else -> refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, memberPath)
        }
    }

    private fun parseNameMember(value: JsonElement, memberPath: String): ScheduleParseResult.Refused? {
        val name = value.asStringOrNull()
        return if (name != null && name.length <= RemoteScheduleResponderCodec.MAX_NAME_LENGTH) {
            null
        } else {
            refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
        }
    }

    private inline fun parseBooleanMember(
        value: JsonElement,
        memberPath: String,
        assign: (Boolean) -> Unit,
    ): ScheduleParseResult.Refused? {
        val parsed = value.asBooleanOrNull()
        return if (parsed == null) {
            refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
        } else {
            assign(parsed)
            null
        }
    }

    private inline fun parseActionMember(
        value: JsonElement,
        memberPath: String,
        assign: (ScheduledOpType) -> Unit,
    ): ScheduleParseResult.Refused? {
        val raw = value.asStringOrNull()
        val mapped = when (raw) {
            "copy" -> ScheduledOpType.COPY
            "move" -> ScheduledOpType.MOVE
            "delete" -> ScheduledOpType.DELETE
            "archive" -> ScheduledOpType.ARCHIVE
            else -> null
        }
        return when {
            raw == null -> refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
            mapped == null -> refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, memberPath)
            else -> {
                assign(mapped)
                null
            }
        }
    }

    private inline fun parseLocationMember(
        value: JsonElement,
        memberPath: String,
        assign: (ParsedScheduleLocation) -> Unit,
    ): ScheduleParseResult.Refused? {
        val obj = value.asObjectOrNull()
            ?: return refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
        val extraKey = obj.keySet().firstOrNull { it != ScheduleKeys.KIND && it !in LOCATION_KEYS }
        val deviceId = obj.str(ScheduleKeys.DEVICE_ID)?.takeIf { it.isNotBlank() }
        val resourceId = obj.str(ScheduleKeys.RESOURCE_ID)?.takeIf { it.isNotBlank() }
        val pathError = if (obj.has(ScheduleKeys.PATH)) {
            validateLocationPath(obj.str(ScheduleKeys.PATH), memberPath)
        } else {
            null
        }
        return when {
            obj.has(ScheduleKeys.KIND) ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$memberPath.${ScheduleKeys.KIND}")
            extraKey != null ->
                refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, "$memberPath.$extraKey")
            deviceId == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$memberPath.${ScheduleKeys.DEVICE_ID}")
            resourceId == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$memberPath.${ScheduleKeys.RESOURCE_ID}")
            pathError != null -> pathError
            else -> {
                assign(ParsedScheduleLocation(deviceId, resourceId))
                null
            }
        }
    }

    private fun validateLocationPath(path: String?, memberPath: String): ScheduleParseResult.Refused? = when {
        path == null || !RemoteScheduleCodec.isValidRelativePath(path) ->
            refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$memberPath.${ScheduleKeys.PATH}")
        path.isNotEmpty() ->
            refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, "$memberPath.${ScheduleKeys.PATH}")
        else -> null
    }

    private inline fun parseFileTypesMember(
        value: JsonElement,
        memberPath: String,
        assign: (Int) -> Unit,
    ): ScheduleParseResult.Refused? {
        val array = value.takeIf { it.isJsonArray }?.asJsonArray
        val tokens = array?.let(::collectStringTokens)
        return if (tokens == null) {
            refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
        } else {
            resolveFileTypesMask(tokens, memberPath, assign)
        }
    }

    private fun collectStringTokens(array: JsonArray): Set<String>? {
        val tokens = if (array.size() == 0) null else LinkedHashSet<String>()
        if (tokens != null) {
            for (el in array) {
                val raw = el.asStringOrNull()
                if (raw == null) {
                    tokens.clear()
                    break
                }
                tokens.add(raw)
            }
        }
        return tokens?.takeIf { it.isNotEmpty() }
    }

    private inline fun resolveFileTypesMask(
        tokens: Set<String>,
        memberPath: String,
        assign: (Int) -> Unit,
    ): ScheduleParseResult.Refused? {
        var refusal: ScheduleParseResult.Refused? = null
        if (ScheduleKeys.ALL_FILE_TYPES in tokens) {
            if (tokens.size == 1) {
                assign(FileTypeFlags.DEFAULT)
            } else {
                refusal = refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
            }
        } else {
            var mask = 0
            for (token in tokens) {
                val flag = SUPPORTED_FILE_TYPES[token]
                if (flag == null) {
                    refusal = refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, memberPath)
                    break
                }
                mask = mask or flag
            }
            if (refusal == null) assign(mask)
        }
        return refusal
    }

    private inline fun parseTimeFilterMember(
        value: JsonElement,
        memberPath: String,
        assign: (TimeFilter) -> Unit,
    ): ScheduleParseResult.Refused? {
        val raw = value.asStringOrNull()
        val mapped = when (raw) {
            RemoteScheduleTimeFilter.ALL.wire -> TimeFilter.ALL
            RemoteScheduleTimeFilter.SINCE_LAST_RUN.wire -> TimeFilter.SINCE_LAST
            RemoteScheduleTimeFilter.LAST_HOUR.wire -> TimeFilter.LAST_HOUR
            RemoteScheduleTimeFilter.LAST_DAY.wire -> TimeFilter.LAST_DAY
            else -> null
        }
        return when {
            raw == null -> refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
            mapped == null -> refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, memberPath)
            else -> {
                assign(mapped)
                null
            }
        }
    }

    private inline fun parseConditionsMember(
        value: JsonElement,
        memberPath: String,
        assign: (ParsedScheduleConditions) -> Unit,
    ): ScheduleParseResult.Refused? {
        val obj = value.asObjectOrNull()
            ?: return refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
        var parsed = ParsedScheduleConditions()
        var refusal: ScheduleParseResult.Refused? = null
        for (key in obj.keySet()) {
            val outcome = parseConditionEntry(key, obj.get(key), "$memberPath.$key", parsed)
            if (outcome.refusal != null) {
                refusal = outcome.refusal
                break
            }
            parsed = outcome.updated
        }
        if (refusal == null && parsed.mergeOnto(ScheduledFileConditions()).hasContradictoryBounds) {
            refusal = refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
        }
        if (refusal == null) assign(parsed)
        return refusal
    }

    private class ConditionStepResult(
        val updated: ParsedScheduleConditions,
        val refusal: ScheduleParseResult.Refused? = null,
    )

    private fun parseConditionEntry(
        key: String,
        el: JsonElement,
        keyPath: String,
        current: ParsedScheduleConditions,
    ): ConditionStepResult = when (key) {
        ScheduleKeys.NAME_MASK -> el.asStringOrNull()?.let { mask ->
            ConditionStepResult(current.copy(nameMask = mask.ifBlank { null }, hasNameMask = true))
        } ?: ConditionStepResult(current, refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, keyPath))
        ScheduleKeys.MIN_AGE_HOURS -> el.asWholeIntOrNull()?.takeIf { it >= 0 }?.let { hours ->
            ConditionStepResult(current.copy(minAgeHours = hours, hasMinAgeHours = true))
        } ?: ConditionStepResult(current, refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, keyPath))
        ScheduleKeys.MAX_AGE_HOURS -> el.asWholeIntOrNull()?.takeIf { it >= 0 }?.let { hours ->
            ConditionStepResult(current.copy(maxAgeHours = hours, hasMaxAgeHours = true))
        } ?: ConditionStepResult(current, refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, keyPath))
        ScheduleKeys.MIN_SIZE_BYTES -> el.asWholeLongOrNull()?.takeIf { it >= 0L }?.let { size ->
            ConditionStepResult(current.copy(minSizeBytes = size, hasMinSizeBytes = true))
        } ?: ConditionStepResult(current, refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, keyPath))
        ScheduleKeys.MAX_SIZE_BYTES -> el.asWholeLongOrNull()?.takeIf { it >= 0L }?.let { size ->
            ConditionStepResult(current.copy(maxSizeBytes = size, hasMaxSizeBytes = true))
        } ?: ConditionStepResult(current, refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, keyPath))
        ScheduleKeys.EXCLUDE_MASK, ScheduleKeys.INCLUDE_HIDDEN ->
            ConditionStepResult(current, refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, keyPath))
        else -> ConditionStepResult(current, refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, keyPath))
    }

    private inline fun parseAtMember(
        value: JsonElement,
        memberPath: String,
        assign: (ParsedScheduleAt) -> Unit,
    ): ScheduleParseResult.Refused? {
        val obj = value.asObjectOrNull()
            ?: return refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
        val extraKey = obj.keySet().firstOrNull { it !in AT_KEYS }
        val hour = obj.wholeInt(ScheduleKeys.HOUR)?.takeIf { it in 0..RemoteScheduleResponderCodec.MAX_HOUR }
        val minute = obj.wholeInt(ScheduleKeys.MINUTE)?.takeIf { it in 0..RemoteScheduleResponderCodec.MAX_MINUTE }
        return when {
            extraKey != null -> refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, "$memberPath.$extraKey")
            hour == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$memberPath.${ScheduleKeys.HOUR}")
            minute == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$memberPath.${ScheduleKeys.MINUTE}")
            else -> {
                assign(ParsedScheduleAt(hour, minute))
                null
            }
        }
    }

    private inline fun parseIntervalMember(
        value: JsonElement,
        memberPath: String,
        assign: (Int) -> Unit,
    ): ScheduleParseResult.Refused? {
        val interval = value.asWholeIntOrNull()?.takeIf {
            it in RemoteScheduleResponderCodec.MIN_INTERVAL_MINUTES..RemoteScheduleResponderCodec.MAX_INTERVAL_MINUTES
        }
        return if (interval == null) {
            refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
        } else {
            assign(interval)
            null
        }
    }

    private inline fun parseConflictMember(
        value: JsonElement,
        memberPath: String,
        assign: (Boolean) -> Unit,
    ): ScheduleParseResult.Refused? {
        val raw = value.asStringOrNull()
        return when (raw) {
            null -> refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, memberPath)
            RemoteScheduleConflict.SKIP.wire -> {
                assign(false)
                null
            }
            RemoteScheduleConflict.OVERWRITE.wire -> {
                assign(true)
                null
            }
            else -> refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, memberPath)
        }
    }

    private fun validateCreateRequirements(state: DefinitionParseState): ScheduleParseResult.Refused? {
        val action = state.action
        val prefix = ScheduleKeys.DEFINITION
        return when {
            action == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$prefix.${ScheduleKeys.ACTION}")
            state.source == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$prefix.${ScheduleKeys.SOURCE}")
            state.at == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$prefix.${ScheduleKeys.AT}")
            state.intervalMinutes == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$prefix.${ScheduleKeys.INTERVAL_MINUTES}")
            action.usesTarget && state.destination == null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$prefix.${ScheduleKeys.DESTINATION}")
            !action.usesTarget && state.destination != null ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$prefix.${ScheduleKeys.DESTINATION}")
            action == ScheduledOpType.DELETE && state.hasConflict ->
                refuse(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, "$prefix.${ScheduleKeys.CONFLICT}")
            else -> null
        }
    }

    private fun rejectUnknownKeys(payload: JsonObject, allowed: Set<String>): ScheduleParseResult.Refused? =
        payload.keySet().firstOrNull { it !in allowed }
            ?.let { refuse(RemoteScheduleResponderCodec.REASON_UNSUPPORTED, it) }

    private fun refuse(reason: String, member: String? = null) = ScheduleParseResult.Refused(reason, member)

    private class DefinitionParseState {
        var enabled: Boolean? = null
        var action: ScheduledOpType? = null
        var source: ParsedScheduleLocation? = null
        var destination: ParsedScheduleLocation? = null
        var fileTypeMask: Int? = null
        var timeFilter: TimeFilter? = null
        var conditions: ParsedScheduleConditions? = null
        var at: ParsedScheduleAt? = null
        var intervalMinutes: Int? = null
        var overwrite: Boolean? = null
        var hasConflict: Boolean = false

        fun toDefinition() = ParsedScheduleDefinition(
            enabled = enabled,
            action = action,
            source = source,
            destination = destination,
            fileTypeMask = fileTypeMask,
            timeFilter = timeFilter,
            conditions = conditions,
            at = at,
            intervalMinutes = intervalMinutes,
            overwrite = overwrite,
            hasConflict = hasConflict,
        )
    }

    private fun JsonObject.str(key: String): String? = get(key)?.asStringOrNull()
    private fun JsonObject.obj(key: String): JsonObject? = get(key)?.asObjectOrNull()
    private fun JsonObject.wholeInt(key: String): Int? = get(key)?.asWholeIntOrNull()

    private fun JsonElement.asObjectOrNull(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonElement.asStringOrNull(): String? =
        takeIf { it.isJsonPrimitive }?.asJsonPrimitive?.takeIf(JsonPrimitive::isString)?.asString

    private fun JsonElement.asBooleanOrNull(): Boolean? =
        takeIf { it.isJsonPrimitive }?.asJsonPrimitive?.takeIf(JsonPrimitive::isBoolean)?.asBoolean

    private fun JsonElement.asWholeIntOrNull(): Int? =
        takeIf { it.isJsonPrimitive }?.asJsonPrimitive?.takeIf(JsonPrimitive::isNumber)?.asDouble?.let { number ->
            val ok = number == floor(number) && number in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()
            if (ok) number.toInt() else null
        }

    private fun JsonElement.asWholeLongOrNull(): Long? =
        takeIf { it.isJsonPrimitive }?.asJsonPrimitive?.takeIf(JsonPrimitive::isNumber)?.asString?.toLongOrNull()
}

private object ScheduleResponseEncoder {

    fun encodeRefused(reason: String, member: String? = null): JsonObject = JsonObject().apply {
        addProperty(ScheduleKeys.V, RemoteScheduleResponderCodec.PROTOCOL_VERSION)
        addProperty(ScheduleKeys.OUTCOME, ScheduleKeys.OUTCOME_REFUSED)
        addProperty(ScheduleKeys.REASON, reason)
        member?.let { addProperty(ScheduleKeys.MEMBER, it) }
    }

    fun encodePlacesOk(places: List<RemoteSchedulePlace>): JsonObject {
        val capped = places.take(RemoteScheduleResponderCodec.MAX_PLACES)
        return encodeBoundedArray(
            totalCount = capped.size,
            initiallyTruncated = places.size > RemoteScheduleResponderCodec.MAX_PLACES,
        ) { count, truncated ->
            JsonObject().apply {
                addProperty(ScheduleKeys.V, RemoteScheduleResponderCodec.PROTOCOL_VERSION)
                addProperty(ScheduleKeys.OUTCOME, ScheduleKeys.OUTCOME_OK)
                add(
                    ScheduleKeys.PLACES,
                    JsonArray().apply { capped.take(count).forEach { add(encodePlace(it)) } },
                )
                addProperty(ScheduleKeys.TRUNCATED, truncated)
            }
        }
    }

    fun encodeListOk(operations: List<RemoteScheduleOperation>): JsonObject {
        val capped = operations.take(RemoteScheduleResponderCodec.MAX_OPERATIONS)
        return encodeBoundedArray(
            totalCount = capped.size,
            initiallyTruncated = operations.size > RemoteScheduleResponderCodec.MAX_OPERATIONS,
        ) { count, truncated ->
            JsonObject().apply {
                addProperty(ScheduleKeys.V, RemoteScheduleResponderCodec.PROTOCOL_VERSION)
                addProperty(ScheduleKeys.OUTCOME, ScheduleKeys.OUTCOME_OK)
                add(
                    ScheduleKeys.OPERATIONS,
                    JsonArray().apply { capped.take(count).forEach { add(encodeOperation(it)) } },
                )
                addProperty(ScheduleKeys.TRUNCATED, truncated)
            }
        }
    }

    fun encodeSaveOk(operationId: String, operation: RemoteScheduleOperation): JsonObject = JsonObject().apply {
        addProperty(ScheduleKeys.V, RemoteScheduleResponderCodec.PROTOCOL_VERSION)
        addProperty(ScheduleKeys.OUTCOME, ScheduleKeys.OUTCOME_OK)
        addProperty(ScheduleKeys.OPERATION_ID, operationId)
        add(ScheduleKeys.OPERATION, encodeOperation(operation))
    }

    fun encodeDeleteOk(): JsonObject = JsonObject().apply {
        addProperty(ScheduleKeys.V, RemoteScheduleResponderCodec.PROTOCOL_VERSION)
        addProperty(ScheduleKeys.OUTCOME, ScheduleKeys.OUTCOME_OK)
    }

    fun encodeRunOk(started: Boolean): JsonObject = JsonObject().apply {
        addProperty(ScheduleKeys.V, RemoteScheduleResponderCodec.PROTOCOL_VERSION)
        addProperty(ScheduleKeys.OUTCOME, ScheduleKeys.OUTCOME_OK)
        addProperty(ScheduleKeys.STARTED, started)
    }

    fun encodeHistoryOk(runs: List<RemoteScheduleRun>, hasMore: Boolean): JsonObject =
        encodeBoundedArray(totalCount = runs.size, initiallyTruncated = hasMore) { count, truncated ->
            JsonObject().apply {
                addProperty(ScheduleKeys.V, RemoteScheduleResponderCodec.PROTOCOL_VERSION)
                addProperty(ScheduleKeys.OUTCOME, ScheduleKeys.OUTCOME_OK)
                add(
                    ScheduleKeys.RUNS,
                    JsonArray().apply { runs.take(count).forEach { add(encodeRun(it)) } },
                )
                addProperty(ScheduleKeys.TRUNCATED, truncated)
            }
        }

    private inline fun encodeBoundedArray(
        totalCount: Int,
        initiallyTruncated: Boolean,
        build: (count: Int, truncated: Boolean) -> JsonObject,
    ): JsonObject {
        var count = totalCount
        var truncated = initiallyTruncated
        while (count >= 0) {
            val candidate = build(count, truncated)
            if (RemoteScheduleResponderCodec.fitsSizeLimit(candidate) || count == 0) return candidate
            count--
            truncated = true
        }
        return encodeRefused(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD)
    }

    private fun encodePlace(place: RemoteSchedulePlace) = JsonObject().apply {
        addProperty(ScheduleKeys.DEVICE_ID, place.deviceId)
        addProperty(ScheduleKeys.RESOURCE_ID, place.resourceId)
        addProperty(ScheduleKeys.NAME, place.name)
        addProperty(ScheduleKeys.READ_ONLY, place.readOnly)
    }

    private fun encodeOperation(operation: RemoteScheduleOperation) = JsonObject().apply {
        addProperty(ScheduleKeys.OPERATION_ID, operation.operationId)
        add(ScheduleKeys.DEFINITION, encodeDefinition(operation.definition))
        add(ScheduleKeys.STATE, encodeState(operation.state))
    }

    private fun encodeDefinition(definition: RemoteScheduleDefinition) = JsonObject().apply {
        addProperty(ScheduleKeys.ENABLED, definition.enabled)
        addProperty(ScheduleKeys.ACTION, definition.action.wire)
        add(ScheduleKeys.SOURCE, encodeLocation(definition.source))
        definition.destination?.let { add(ScheduleKeys.DESTINATION, encodeLocation(it)) }
        if (definition.action.supportsFilters) {
            add(ScheduleKeys.FILE_TYPES, encodeFileTypes(definition.fileTypes))
            addProperty(ScheduleKeys.TIME_FILTER, definition.timeFilter.wire)
            definition.conditions?.let(::encodeConditions)?.takeIf { it.size() > 0 }?.let {
                add(ScheduleKeys.CONDITIONS, it)
            }
        }
        add(
            ScheduleKeys.AT,
            JsonObject().apply {
                addProperty(ScheduleKeys.HOUR, definition.at.hour)
                addProperty(ScheduleKeys.MINUTE, definition.at.minute)
            },
        )
        addProperty(ScheduleKeys.INTERVAL_MINUTES, definition.intervalMinutes)
        if (definition.action.supportsConflict) {
            definition.conflict?.let { addProperty(ScheduleKeys.CONFLICT, it.wire) }
        }
    }

    private fun encodeLocation(location: RemoteScheduleLocation) = JsonObject().apply {
        when (location) {
            is RemoteScheduleLocation.Resource -> {
                addProperty(ScheduleKeys.DEVICE_ID, location.deviceId)
                addProperty(ScheduleKeys.RESOURCE_ID, location.resourceId)
                addProperty(ScheduleKeys.PATH, location.path)
            }
            is RemoteScheduleLocation.LocalDisplay -> {
                addProperty(ScheduleKeys.KIND, ScheduleKeys.LOCAL_KIND)
                addProperty(ScheduleKeys.LABEL, location.label)
            }
        }
    }

    private fun encodeFileTypes(types: Set<RemoteScheduleFileType>) = JsonArray().apply {
        if (types.isEmpty()) {
            add(ScheduleKeys.ALL_FILE_TYPES)
        } else {
            types.sortedBy { it.ordinal }.forEach { add(it.wire) }
        }
    }

    private fun encodeConditions(conditions: RemoteScheduleConditions) = JsonObject().apply {
        conditions.nameMask?.takeIf { it.isNotEmpty() }?.let { addProperty(ScheduleKeys.NAME_MASK, it) }
        conditions.minAgeHours?.let { addProperty(ScheduleKeys.MIN_AGE_HOURS, it) }
        conditions.maxAgeHours?.let { addProperty(ScheduleKeys.MAX_AGE_HOURS, it) }
        conditions.minSizeBytes?.let { addProperty(ScheduleKeys.MIN_SIZE_BYTES, it) }
        conditions.maxSizeBytes?.let { addProperty(ScheduleKeys.MAX_SIZE_BYTES, it) }
    }

    private fun encodeState(state: RemoteScheduleState) = JsonObject().apply {
        state.lastRunAt?.let { addProperty(ScheduleKeys.LAST_RUN_AT, it) }
        state.lastSuccessAt?.let { addProperty(ScheduleKeys.LAST_SUCCESS_AT, it) }
        state.nextRunAt?.let { addProperty(ScheduleKeys.NEXT_RUN_AT, it) }
        addProperty(ScheduleKeys.LAST_OUTCOME, state.lastOutcome.wire)
        addProperty(ScheduleKeys.LAST_FILE_COUNT, state.lastFileCount)
        addProperty(ScheduleKeys.LAST_FAILED_COUNT, state.lastFailedCount)
        addProperty(ScheduleKeys.RUNNING, state.running)
        addProperty(ScheduleKeys.HALT, state.halt.wire)
        state.haltReason?.let { addProperty(ScheduleKeys.HALT_REASON, it.wire) }
    }

    private fun encodeRun(run: RemoteScheduleRun) = JsonObject().apply {
        run.startedAt?.let { addProperty(ScheduleKeys.STARTED_AT, it) }
        run.finishedAt?.let { addProperty(ScheduleKeys.FINISHED_AT, it) }
        addProperty(ScheduleKeys.TRIGGER, run.trigger.wire)
        addProperty(ScheduleKeys.OUTCOME, run.outcome.wire)
        addProperty(ScheduleKeys.FILES, run.files)
        addProperty(ScheduleKeys.FAILED, run.failed)
        run.reason?.let { addProperty(ScheduleKeys.REASON, it.wire) }
    }
}
