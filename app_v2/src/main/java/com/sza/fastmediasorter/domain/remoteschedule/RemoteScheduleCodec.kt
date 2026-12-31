package com.sza.fastmediasorter.domain.remoteschedule

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * Strict encoder and decoder for all six remote-schedule verbs (`DEVICE-EXCHANGE` 1.15 items `FR` and `FS`).
 * Never emits the read-only `sealed` member and emits only modified members on partial updates.
 */
@Suppress("TooManyFunctions")
object RemoteScheduleCodec {

    const val PROTOCOL_VERSION = 1
    const val MAX_CLEAR_PAYLOAD_BYTES = 65_536
    const val MIN_INTERVAL_MINUTES = 15
    const val MAX_NAME_LENGTH = 80
    const val MIN_KEEP_COUNT = 1
    const val MAX_KEEP_COUNT = 999
    const val MIN_HISTORY_LIMIT = 1
    const val MAX_HISTORY_LIMIT = 50
    const val DEFAULT_HISTORY_LIMIT = 50
    const val MAX_HOUR = 23
    const val MAX_MINUTE = 59

    private const val VERB_PLACES = "places"
    private const val VERB_LIST = "list"
    private const val VERB_SAVE = "save"
    private const val VERB_DELETE = "delete"
    private const val VERB_RUN = "run"
    private const val VERB_HISTORY = "history"

    private const val OUTCOME_OK = "ok"
    private const val OUTCOME_REFUSED = "refused"
    private const val LOCAL_KIND = "local"
    private const val ALL_FILE_TYPES = "all"

    private const val KEY_V = "v"
    private const val KEY_VERB = "verb"
    private const val KEY_OUTCOME = "outcome"
    private const val KEY_REASON = "reason"
    private const val KEY_MEMBER = "member"
    private const val KEY_PLACES = "places"
    private const val KEY_OPERATIONS = "operations"
    private const val KEY_OPERATION_ID = "operationId"
    private const val KEY_OPERATION = "operation"
    private const val KEY_DEFINITION = "definition"
    private const val KEY_STATE = "state"
    private const val KEY_STARTED = "started"
    private const val KEY_RUNS = "runs"
    private const val KEY_LIMIT = "limit"
    private const val KEY_TRUNCATED = "truncated"

    private const val KEY_DEVICE_ID = "deviceId"
    private const val KEY_RESOURCE_ID = "resourceId"
    private const val KEY_PATH = "path"
    private const val KEY_KIND = "kind"
    private const val KEY_LABEL = "label"
    private const val KEY_NAME = "name"
    private const val KEY_READ_ONLY = "readOnly"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_ACTION = "action"
    private const val KEY_SOURCE = "source"
    private const val KEY_DESTINATION = "destination"
    private const val KEY_FILE_TYPES = "fileTypes"
    private const val KEY_TIME_FILTER = "timeFilter"
    private const val KEY_CONDITIONS = "conditions"
    private const val KEY_AT = "at"
    private const val KEY_HOUR = "hour"
    private const val KEY_MINUTE = "minute"
    private const val KEY_INTERVAL_MINUTES = "intervalMinutes"
    private const val KEY_CONFLICT = "conflict"
    private const val KEY_DELETE_ORIGINALS = "deleteOriginalsAfterVerify"
    private const val KEY_KEEP_COUNT = "keepCount"
    private const val KEY_SEALED = "sealed"

    private const val KEY_NAME_MASK = "nameMask"
    private const val KEY_EXCLUDE_MASK = "excludeMask"
    private const val KEY_MIN_AGE_HOURS = "minAgeHours"
    private const val KEY_MAX_AGE_HOURS = "maxAgeHours"
    private const val KEY_MIN_SIZE_BYTES = "minSizeBytes"
    private const val KEY_MAX_SIZE_BYTES = "maxSizeBytes"
    private const val KEY_INCLUDE_HIDDEN = "includeHidden"

    private const val KEY_LAST_RUN_AT = "lastRunAt"
    private const val KEY_LAST_SUCCESS_AT = "lastSuccessAt"
    private const val KEY_NEXT_RUN_AT = "nextRunAt"
    private const val KEY_LAST_OUTCOME = "lastOutcome"
    private const val KEY_LAST_FILE_COUNT = "lastFileCount"
    private const val KEY_LAST_FAILED_COUNT = "lastFailedCount"
    private const val KEY_RUNNING = "running"
    private const val KEY_HALT = "halt"
    private const val KEY_HALT_REASON = "haltReason"

    private const val KEY_STARTED_AT = "startedAt"
    private const val KEY_FINISHED_AT = "finishedAt"
    private const val KEY_TRIGGER = "trigger"
    private const val KEY_FILES = "files"
    private const val KEY_FAILED = "failed"

    fun encodePlacesRequest(): JsonObject = requestHead(VERB_PLACES)

    fun encodeListRequest(): JsonObject = requestHead(VERB_LIST)

    fun encodeDeleteRequest(operationId: String): JsonObject {
        require(operationId.isNotBlank()) { "operationId is required" }
        return requestHead(VERB_DELETE).apply { addProperty(KEY_OPERATION_ID, operationId) }
    }

    fun encodeRunRequest(operationId: String): JsonObject {
        require(operationId.isNotBlank()) { "operationId is required" }
        return requestHead(VERB_RUN).apply { addProperty(KEY_OPERATION_ID, operationId) }
    }

    fun encodeHistoryRequest(operationId: String, limit: Int = DEFAULT_HISTORY_LIMIT): JsonObject {
        require(operationId.isNotBlank()) { "operationId is required" }
        require(limit in MIN_HISTORY_LIMIT..MAX_HISTORY_LIMIT) {
            "limit must be in $MIN_HISTORY_LIMIT..$MAX_HISTORY_LIMIT"
        }
        return requestHead(VERB_HISTORY).apply {
            addProperty(KEY_OPERATION_ID, operationId)
            addProperty(KEY_LIMIT, limit)
        }
    }

    fun encodeCreateRequest(definition: RemoteScheduleDefinition): JsonObject {
        validateDefinition(definition, allowLocalLocations = false)
        val defJson = JsonObject().apply {
            definition.name?.trim()?.takeIf { it.isNotEmpty() }?.let { addProperty(KEY_NAME, it) }
            addProperty(KEY_ENABLED, definition.enabled)
            addProperty(KEY_ACTION, definition.action.wire)
            add(KEY_SOURCE, encodeLocation(definition.source as RemoteScheduleLocation.Resource))
            if (definition.action.requiresDestination) {
                add(KEY_DESTINATION, encodeLocation(definition.destination as RemoteScheduleLocation.Resource))
            }
            if (definition.action.supportsFilters) {
                add(KEY_FILE_TYPES, encodeFileTypes(definition.fileTypes))
                addProperty(KEY_TIME_FILTER, definition.timeFilter.wire)
                definition.conditions
                    ?.let(::encodeConditions)
                    ?.takeIf { it.size() > 0 }
                    ?.let { add(KEY_CONDITIONS, it) }
            }
            add(KEY_AT, encodeTimeOfDay(definition.at))
            addProperty(KEY_INTERVAL_MINUTES, definition.intervalMinutes)
            if (definition.action.supportsConflict) {
                definition.conflict?.let { addProperty(KEY_CONFLICT, it.wire) }
            }
            if (definition.action == RemoteScheduleAction.ARCHIVE) {
                definition.deleteOriginalsAfterVerify?.let { addProperty(KEY_DELETE_ORIGINALS, it) }
            }
            if (definition.action == RemoteScheduleAction.BACKUP) {
                definition.keepCount?.let { addProperty(KEY_KEEP_COUNT, it) }
            }
        }
        return requestHead(VERB_SAVE).apply { add(KEY_DEFINITION, defJson) }
    }

    /**
     * Item `FS`: an edit sends only changed members and replaces `source`, `destination`, `conditions`, and `at` whole.
     * Never emits `sealed`; rejects definition changes when [original] is sealed.
     */
    fun encodeUpdateRequest(
        operationId: String,
        original: RemoteScheduleDefinition,
        edited: RemoteScheduleDefinition,
    ): JsonObject {
        require(operationId.isNotBlank()) { "operationId is required" }
        return if (original.sealed) {
            val nonEnabledChanged = original.copy(enabled = edited.enabled, sealed = true) !=
                edited.copy(sealed = true)
            require(!nonEnabledChanged) { "sealed backup definitions cannot be edited" }
            encodeToggleEnabledRequest(operationId, edited.enabled)
        } else {
            validateDefinition(edited, allowLocalLocations = true)
            val patch = buildUpdatePatch(original, edited)
            requestHead(VERB_SAVE).apply {
                addProperty(KEY_OPERATION_ID, operationId)
                add(KEY_DEFINITION, patch)
            }
        }
    }

    fun encodeToggleEnabledRequest(operationId: String, enabled: Boolean): JsonObject {
        require(operationId.isNotBlank()) { "operationId is required" }
        val defJson = JsonObject().apply { addProperty(KEY_ENABLED, enabled) }
        return requestHead(VERB_SAVE).apply {
            addProperty(KEY_OPERATION_ID, operationId)
            add(KEY_DEFINITION, defJson)
        }
    }

    /** True when [path] is empty or `/`-separated segments with no leading `/`, `.`, or `..`. */
    fun isValidRelativePath(path: String): Boolean = when {
        path.isEmpty() -> true
        path.startsWith("/") || path.endsWith("/") -> false
        else -> path.split('/').all { segment -> segment.isNotEmpty() && segment != "." && segment != ".." }
    }

    fun fitsSizeLimit(payload: JsonObject): Boolean =
        payload.toString().toByteArray(Charsets.UTF_8).size <= MAX_CLEAR_PAYLOAD_BYTES

    fun decodePlacesResponse(payload: JsonObject): RemoteScheduleOutcome<RemoteSchedulePlacesResult> =
        decodeOk(payload) {
            val arr = payload.array(KEY_PLACES) ?: return@decodeOk null
            val places = arr.map { element ->
                decodePlace(element) ?: return@decodeOk null
            }
            RemoteSchedulePlacesResult(places, payload.bool(KEY_TRUNCATED) ?: false)
        }

    fun decodeListResponse(payload: JsonObject): RemoteScheduleOutcome<RemoteScheduleListResult> =
        decodeOk(payload) {
            val arr = payload.array(KEY_OPERATIONS) ?: return@decodeOk null
            val ops = arr.map { element ->
                element.asObjectOrNull()?.let(::decodeOperation) ?: return@decodeOk null
            }
            RemoteScheduleListResult(ops, payload.bool(KEY_TRUNCATED) ?: false)
        }

    fun decodeSaveResponse(payload: JsonObject): RemoteScheduleOutcome<RemoteScheduleSaveResult> =
        decodeOk(payload) {
            val opId = payload.str(KEY_OPERATION_ID)?.takeIf { it.isNotEmpty() } ?: return@decodeOk null
            val op = payload.obj(KEY_OPERATION)?.let(::decodeOperation) ?: return@decodeOk null
            RemoteScheduleSaveResult(opId, op)
        }

    fun decodeDeleteResponse(payload: JsonObject): RemoteScheduleOutcome<Unit> =
        decodeOk(payload) { Unit }

    fun decodeRunResponse(payload: JsonObject): RemoteScheduleOutcome<RemoteScheduleRunResult> =
        decodeOk(payload) {
            payload.bool(KEY_STARTED)?.let(::RemoteScheduleRunResult)
        }

    fun decodeHistoryResponse(payload: JsonObject): RemoteScheduleOutcome<RemoteScheduleHistoryResult> =
        decodeOk(payload) {
            val arr = payload.array(KEY_RUNS) ?: return@decodeOk null
            val runs = arr.map { element ->
                decodeRun(element) ?: return@decodeOk null
            }
            RemoteScheduleHistoryResult(runs, payload.bool(KEY_TRUNCATED) ?: false)
        }

    fun parseIsoEpochMillis(raw: String?): Long? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            Instant.parse(text).toEpochMilli()
        } catch (_: DateTimeParseException) {
            try {
                OffsetDateTime.parse(text).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }

    private inline fun <T> decodeOk(
        payload: JsonObject,
        parse: () -> T?,
    ): RemoteScheduleOutcome<T> {
        val failure = refusalOrMalformed(payload)
        return if (failure != null) {
            failure
        } else {
            parse()?.let { RemoteScheduleOutcome.Ok(it) } ?: RemoteScheduleOutcome.SealedFailed
        }
    }

    private fun decodePlace(element: JsonElement): RemoteSchedulePlace? {
        val obj = element.asObjectOrNull()
        val deviceId = obj?.str(KEY_DEVICE_ID)
        val resourceId = obj?.str(KEY_RESOURCE_ID)
        val name = obj?.str(KEY_NAME)
        val valid = listOf(obj, deviceId, resourceId, name).all { it != null }
        return if (valid) {
            RemoteSchedulePlace(
                deviceId = requireNotNull(deviceId),
                resourceId = requireNotNull(resourceId),
                name = requireNotNull(name),
                readOnly = obj?.bool(KEY_READ_ONLY) ?: false,
            )
        } else {
            null
        }
    }

    private fun decodeRun(element: JsonElement): RemoteScheduleRun? =
        element.asObjectOrNull()?.let { obj ->
            RemoteScheduleRun(
                startedAt = obj.str(KEY_STARTED_AT),
                finishedAt = obj.str(KEY_FINISHED_AT),
                trigger = RemoteScheduleTrigger.fromWire(obj.str(KEY_TRIGGER)),
                outcome = RemoteScheduleRunOutcome.fromWire(obj.str(KEY_OUTCOME)),
                files = obj.int(KEY_FILES) ?: 0,
                failed = obj.int(KEY_FAILED) ?: 0,
                reason = RemoteScheduleReason.fromWire(obj.str(KEY_REASON)),
            )
        }

    private fun buildUpdatePatch(
        original: RemoteScheduleDefinition,
        edited: RemoteScheduleDefinition,
    ): JsonObject = JsonObject().apply {
        val oldName = original.name?.trim()?.takeIf { it.isNotEmpty() }
        val newName = edited.name?.trim()?.takeIf { it.isNotEmpty() }
        if (oldName != newName && newName != null) addProperty(KEY_NAME, newName)
        if (original.enabled != edited.enabled) addProperty(KEY_ENABLED, edited.enabled)
        if (original.action != edited.action) addProperty(KEY_ACTION, edited.action.wire)
        if (original.source != edited.source && edited.source is RemoteScheduleLocation.Resource) {
            add(KEY_SOURCE, encodeLocation(edited.source))
        }
        if (original.destination != edited.destination && edited.action.requiresDestination) {
            (edited.destination as? RemoteScheduleLocation.Resource)?.let { add(KEY_DESTINATION, encodeLocation(it)) }
        }
        if (edited.action.supportsFilters) {
            appendFilterPatch(original, edited)
        }
        if (original.at != edited.at) add(KEY_AT, encodeTimeOfDay(edited.at))
        if (original.intervalMinutes != edited.intervalMinutes) {
            addProperty(KEY_INTERVAL_MINUTES, edited.intervalMinutes)
        }
        appendActionSpecificPatch(original, edited)
        if (size() == 0) addProperty(KEY_ENABLED, edited.enabled)
    }

    private fun JsonObject.appendFilterPatch(
        original: RemoteScheduleDefinition,
        edited: RemoteScheduleDefinition,
    ) {
        if (original.fileTypes != edited.fileTypes || original.action != edited.action) {
            add(KEY_FILE_TYPES, encodeFileTypes(edited.fileTypes))
        }
        if (original.timeFilter != edited.timeFilter || original.action != edited.action) {
            addProperty(KEY_TIME_FILTER, edited.timeFilter.wire)
        }
        if (original.conditions != edited.conditions) {
            add(KEY_CONDITIONS, edited.conditions?.let(::encodeConditions) ?: JsonObject())
        }
    }

    private fun JsonObject.appendActionSpecificPatch(
        original: RemoteScheduleDefinition,
        edited: RemoteScheduleDefinition,
    ) {
        if (edited.action.supportsConflict && original.conflict != edited.conflict) {
            edited.conflict?.let { addProperty(KEY_CONFLICT, it.wire) }
        }
        if (edited.action == RemoteScheduleAction.ARCHIVE &&
            original.deleteOriginalsAfterVerify != edited.deleteOriginalsAfterVerify
        ) {
            edited.deleteOriginalsAfterVerify?.let { addProperty(KEY_DELETE_ORIGINALS, it) }
        }
        if (edited.action == RemoteScheduleAction.BACKUP && original.keepCount != edited.keepCount) {
            edited.keepCount?.let { addProperty(KEY_KEEP_COUNT, it) }
        }
    }

    private fun validateDefinition(definition: RemoteScheduleDefinition, allowLocalLocations: Boolean) {
        definition.name?.trim()?.let {
            require(it.length <= MAX_NAME_LENGTH) { "name exceeds $MAX_NAME_LENGTH characters" }
        }
        validateLocation(definition.source, allowLocalLocations, "source")
        if (definition.action.requiresDestination) {
            val dest = requireNotNull(definition.destination) { "destination is required" }
            validateLocation(dest, allowLocalLocations, "destination")
        } else {
            require(definition.destination == null) { "delete action must not carry destination" }
        }
        require(definition.at.hour in 0..MAX_HOUR) { "hour out of range" }
        require(definition.at.minute in 0..MAX_MINUTE) { "minute out of range" }
        require(definition.intervalMinutes >= MIN_INTERVAL_MINUTES) {
            "intervalMinutes must be at least $MIN_INTERVAL_MINUTES"
        }
        if (definition.action == RemoteScheduleAction.BACKUP) {
            definition.keepCount?.let {
                require(it in MIN_KEEP_COUNT..MAX_KEEP_COUNT) { "keepCount out of range" }
            }
        }
    }

    private fun validateLocation(location: RemoteScheduleLocation, allowLocal: Boolean, role: String) {
        when (location) {
            is RemoteScheduleLocation.Resource -> {
                require(location.deviceId.isNotBlank() && location.resourceId.isNotBlank()) {
                    "$role location ids must be non-blank"
                }
                require(isValidRelativePath(location.path)) { "invalid relative path for $role" }
            }
            is RemoteScheduleLocation.LocalDisplay ->
                require(allowLocal) { "local display location cannot be written" }
        }
    }

    private fun requestHead(verb: String): JsonObject = JsonObject().apply {
        addProperty(KEY_V, PROTOCOL_VERSION)
        addProperty(KEY_VERB, verb)
    }

    private fun refusalOrMalformed(payload: JsonObject): RemoteScheduleOutcome<Nothing>? {
        val version = payload.int(KEY_V)
        return when {
            version != PROTOCOL_VERSION -> RemoteScheduleOutcome.SealedFailed
            payload.str(KEY_OUTCOME) == OUTCOME_OK -> null
            payload.str(KEY_OUTCOME) == OUTCOME_REFUSED -> {
                val reason = payload.str(KEY_REASON)
                if (reason != null) {
                    RemoteScheduleOutcome.DeviceRefused(reason, payload.str(KEY_MEMBER))
                } else {
                    RemoteScheduleOutcome.SealedFailed
                }
            }
            else -> RemoteScheduleOutcome.SealedFailed
        }
    }

    private fun decodeOperation(obj: JsonObject): RemoteScheduleOperation? {
        val operationId = obj.str(KEY_OPERATION_ID)?.takeIf { it.isNotEmpty() }
        val definition = obj.obj(KEY_DEFINITION)?.let(::decodeDefinition)
        val stateObj = obj.obj(KEY_STATE)
        return if (operationId != null && definition != null && stateObj != null) {
            RemoteScheduleOperation(operationId, definition, decodeState(stateObj))
        } else {
            null
        }
    }

    private fun decodeDefinition(obj: JsonObject): RemoteScheduleDefinition? {
        val action = RemoteScheduleAction.fromWire(obj.str(KEY_ACTION))
        val source = obj.obj(KEY_SOURCE)?.let(::decodeLocation)
        val atObj = obj.obj(KEY_AT)
        val hour = atObj?.int(KEY_HOUR)?.takeIf { it in 0..MAX_HOUR }
        val minute = atObj?.int(KEY_MINUTE)?.takeIf { it in 0..MAX_MINUTE }
        val interval = obj.int(KEY_INTERVAL_MINUTES)
        val valid = listOf(action, source, hour, minute, interval).all { it != null }
        return if (valid) {
            val fileTypes = obj.array(KEY_FILE_TYPES)?.mapNotNull { el ->
                el.asStringOrNull()?.takeIf { it != ALL_FILE_TYPES }?.let(RemoteScheduleFileType::fromWire)
            }?.toSet().orEmpty()
            val timeFilter = RemoteScheduleTimeFilter.fromWire(obj.str(KEY_TIME_FILTER))
                ?: RemoteScheduleTimeFilter.ALL
            RemoteScheduleDefinition(
                name = obj.str(KEY_NAME),
                enabled = obj.bool(KEY_ENABLED) ?: true,
                action = requireNotNull(action),
                source = requireNotNull(source),
                destination = obj.obj(KEY_DESTINATION)?.let(::decodeLocation),
                fileTypes = fileTypes,
                timeFilter = timeFilter,
                conditions = obj.obj(KEY_CONDITIONS)?.let(::decodeConditions),
                at = RemoteScheduleTimeOfDay(requireNotNull(hour), requireNotNull(minute)),
                intervalMinutes = requireNotNull(interval),
                conflict = RemoteScheduleConflict.fromWire(obj.str(KEY_CONFLICT)),
                deleteOriginalsAfterVerify = obj.bool(KEY_DELETE_ORIGINALS),
                keepCount = obj.int(KEY_KEEP_COUNT),
                sealed = obj.bool(KEY_SEALED) ?: false,
            )
        } else {
            null
        }
    }

    private fun decodeLocation(obj: JsonObject): RemoteScheduleLocation? =
        if (obj.str(KEY_KIND) == LOCAL_KIND) {
            obj.str(KEY_LABEL)?.let(RemoteScheduleLocation::LocalDisplay)
        } else {
            val deviceId = obj.str(KEY_DEVICE_ID)
            val resourceId = obj.str(KEY_RESOURCE_ID)
            if (deviceId != null && resourceId != null) {
                RemoteScheduleLocation.Resource(deviceId, resourceId, obj.str(KEY_PATH).orEmpty())
            } else {
                null
            }
        }

    private fun decodeConditions(obj: JsonObject): RemoteScheduleConditions = RemoteScheduleConditions(
        nameMask = obj.str(KEY_NAME_MASK),
        excludeMask = obj.str(KEY_EXCLUDE_MASK),
        minAgeHours = obj.int(KEY_MIN_AGE_HOURS),
        maxAgeHours = obj.int(KEY_MAX_AGE_HOURS),
        minSizeBytes = obj.long(KEY_MIN_SIZE_BYTES),
        maxSizeBytes = obj.long(KEY_MAX_SIZE_BYTES),
        includeHidden = obj.bool(KEY_INCLUDE_HIDDEN),
    )

    private fun decodeState(obj: JsonObject): RemoteScheduleState = RemoteScheduleState(
        lastRunAt = obj.str(KEY_LAST_RUN_AT),
        lastSuccessAt = obj.str(KEY_LAST_SUCCESS_AT),
        nextRunAt = obj.str(KEY_NEXT_RUN_AT),
        lastOutcome = RemoteScheduleRunOutcome.fromWire(obj.str(KEY_LAST_OUTCOME)),
        lastFileCount = obj.int(KEY_LAST_FILE_COUNT) ?: 0,
        lastFailedCount = obj.int(KEY_LAST_FAILED_COUNT) ?: 0,
        running = obj.bool(KEY_RUNNING) ?: false,
        halt = RemoteScheduleHalt.fromWire(obj.str(KEY_HALT)),
        haltReason = RemoteScheduleReason.fromWire(obj.str(KEY_HALT_REASON)),
    )

    private fun encodeLocation(location: RemoteScheduleLocation.Resource): JsonObject = JsonObject().apply {
        addProperty(KEY_DEVICE_ID, location.deviceId)
        addProperty(KEY_RESOURCE_ID, location.resourceId)
        addProperty(KEY_PATH, location.path)
    }

    private fun encodeTimeOfDay(at: RemoteScheduleTimeOfDay): JsonObject = JsonObject().apply {
        addProperty(KEY_HOUR, at.hour)
        addProperty(KEY_MINUTE, at.minute)
    }

    private fun encodeFileTypes(types: Set<RemoteScheduleFileType>): JsonArray = JsonArray().apply {
        if (types.isEmpty()) {
            add(ALL_FILE_TYPES)
        } else {
            types.sortedBy { it.ordinal }.forEach { add(it.wire) }
        }
    }

    private fun encodeConditions(conditions: RemoteScheduleConditions): JsonObject = JsonObject().apply {
        conditions.nameMask?.takeIf { it.isNotEmpty() }?.let { addProperty(KEY_NAME_MASK, it) }
        conditions.excludeMask?.takeIf { it.isNotEmpty() }?.let { addProperty(KEY_EXCLUDE_MASK, it) }
        conditions.minAgeHours?.let { addProperty(KEY_MIN_AGE_HOURS, it) }
        conditions.maxAgeHours?.let { addProperty(KEY_MAX_AGE_HOURS, it) }
        conditions.minSizeBytes?.let { addProperty(KEY_MIN_SIZE_BYTES, it) }
        conditions.maxSizeBytes?.let { addProperty(KEY_MAX_SIZE_BYTES, it) }
        conditions.includeHidden?.let { addProperty(KEY_INCLUDE_HIDDEN, it) }
    }

    private fun JsonObject.str(key: String): String? = get(key)?.asStringOrNull()

    private fun JsonObject.int(key: String): Int? =
        get(key)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive
            ?.takeIf(JsonPrimitive::isNumber)?.asString?.toIntOrNull()

    private fun JsonObject.long(key: String): Long? =
        get(key)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive
            ?.takeIf(JsonPrimitive::isNumber)?.asString?.toLongOrNull()

    private fun JsonObject.bool(key: String): Boolean? =
        get(key)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive
            ?.takeIf(JsonPrimitive::isBoolean)?.asBoolean

    private fun JsonObject.obj(key: String): JsonObject? = get(key)?.asObjectOrNull()

    private fun JsonObject.array(key: String): JsonArray? =
        get(key)?.takeIf(JsonElement::isJsonArray)?.asJsonArray

    private fun JsonElement.asObjectOrNull(): JsonObject? =
        takeIf(JsonElement::isJsonObject)?.asJsonObject

    private fun JsonElement.asStringOrNull(): String? =
        takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive
            ?.takeIf(JsonPrimitive::isString)?.asString
}
