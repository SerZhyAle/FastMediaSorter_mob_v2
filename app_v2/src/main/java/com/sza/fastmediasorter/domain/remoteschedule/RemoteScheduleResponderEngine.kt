package com.sza.fastmediasorter.domain.remoteschedule

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.RemoteScheduleConsentNotifier
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.repository.settings.RemoteScheduleConsentStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.FileTypeFlags
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ScheduledFileConditions
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.ScheduledRunOutcome
import com.sza.fastmediasorter.domain.model.ScheduledRunReason
import com.sza.fastmediasorter.domain.model.ScheduledRunRecord
import com.sza.fastmediasorter.domain.model.ScheduledRunStatus
import com.sza.fastmediasorter.domain.model.TimeFilter
import com.sza.fastmediasorter.domain.model.computeNextRunAt
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.domain.repository.ScheduledRunJournalRepository
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** Domain seams for [RemoteScheduleResponderEngine] so JVM tests need no Android framework mocks. */
internal interface ScheduleResponderGateway {
    suspend fun consentPolicy(): RemoteScheduleConsentPolicy
    suspend fun resolvePlaces(
        entry: DeviceExchangeAccountEntry,
        directory: DeviceExchangeDirectory,
    ): List<ResolvedSchedulePlace>
    suspend fun allResources(): List<MediaResource>
    suspend fun allOperations(): List<ScheduledOperation>
    suspend fun operationById(id: Long): ScheduledOperation?
    suspend fun upsertOperation(operation: ScheduledOperation): Long
    suspend fun updateOperation(operation: ScheduledOperation)
    suspend fun deleteOperation(id: Long)
    suspend fun readJournal(id: Long): List<ScheduledRunRecord>
    suspend fun clearJournal(id: Long)
    suspend fun isOperationRunning(id: Long): Boolean
    suspend fun scheduleUnlessPaused(operation: ScheduledOperation)
    fun cancelOperation(id: Long)
    fun runNow(id: Long)
    fun formatPrompt(spec: ScheduleConsentPromptSpec): String
}

internal sealed interface ScheduleConsentPromptSpec {
    data class Create(
        val action: ScheduledOpType,
        val sourceName: String,
        val destName: String?,
        val hour: Int,
        val minute: Int,
    ) : ScheduleConsentPromptSpec

    data class Update(val action: ScheduledOpType, val sourceName: String, val destName: String?) :
        ScheduleConsentPromptSpec

    data class Delete(val action: ScheduledOpType, val sourceName: String, val destName: String?) :
        ScheduleConsentPromptSpec

    data class Run(val action: ScheduledOpType, val sourceName: String, val destName: String?) :
        ScheduleConsentPromptSpec
}

/**
 * Handles `DEVICE-EXCHANGE` 1.15 `schedule-request` payloads serially (`items FQ-FU`): checks the
 * 256-entry per-requester replay ring, enforces the consent setting (`ask` / `always` / `never`),
 * validates targets, places, PINs, and read-only rules before prompting, cancels cleanly on
 * disconnect without partial saves, and applies verified `save` / `delete` / `run` mutations.
 */
@Singleton
class RemoteScheduleResponderEngine internal constructor(
    private val gateway: ScheduleResponderGateway,
    private val prompter: RemoteScheduleConsentPrompter,
    private val ring: RemoteScheduleRequestRing,
    private val nowMs: () -> Long,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        consentStore: RemoteScheduleConsentStore,
        prompter: RemoteScheduleConsentNotifier,
        placeResolver: RemoteSchedulePlaceResolver,
        operationRepository: ScheduledOperationRepository,
        journalRepository: ScheduledRunJournalRepository,
        resourceRepository: ResourceRepository,
        scheduler: WorkManagerScheduler,
        ring: RemoteScheduleRequestRing,
    ) : this(
        gateway = AndroidScheduleResponderGateway(
            context = context,
            consentStore = consentStore,
            placeResolver = placeResolver,
            operationRepository = operationRepository,
            journalRepository = journalRepository,
            resourceRepository = resourceRepository,
            scheduler = scheduler,
        ),
        prompter = prompter,
        ring = ring,
        nowMs = System::currentTimeMillis,
    )

    private val mutex = Mutex()

    /**
     * Processes one opened request. Returns null only when [disconnectSignal] cancelled a pending
     * `ask` prompt (`F8-07`), leaving zero partial saves and zero ring entry.
     */
    suspend fun handle(
        entry: DeviceExchangeAccountEntry,
        directory: DeviceExchangeDirectory,
        requesterId: String,
        requesterName: String,
        requestId: String,
        payload: JsonObject,
        disconnectSignal: Flow<Unit>,
    ): JsonObject? = mutex.withLock {
        val replayed = ring.find(requesterId, requestId)
        val policy = gateway.consentPolicy()
        val parsed = if (replayed == null && policy != RemoteScheduleConsentPolicy.NEVER) {
            RemoteScheduleResponderCodec.parseRequest(payload)
        } else {
            null
        }
        when {
            replayed != null -> replayed
            policy == RemoteScheduleConsentPolicy.NEVER ->
                recordAndReturn(
                    requesterId,
                    requestId,
                    RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_NOT_PERMITTED),
                )
            parsed is ScheduleParseResult.Refused ->
                recordAndReturn(
                    requesterId,
                    requestId,
                    RemoteScheduleResponderCodec.encodeRefused(parsed.reason, parsed.member),
                )
            parsed is ScheduleParseResult.Valid ->
                dispatchRequest(
                    ScheduleRequestContext(
                        entry = entry,
                        directory = directory,
                        requesterId = requesterId,
                        requesterName = requesterName,
                        requestId = requestId,
                        policy = policy,
                        disconnectSignal = disconnectSignal,
                    ),
                    parsed.request,
                )
            else -> null
        }
    }

    private class ScheduleRequestContext(
        val entry: DeviceExchangeAccountEntry,
        val directory: DeviceExchangeDirectory,
        val requesterId: String,
        val requesterName: String,
        val requestId: String,
        val policy: RemoteScheduleConsentPolicy,
        val disconnectSignal: Flow<Unit>,
    )

    private suspend fun dispatchRequest(
        ctx: ScheduleRequestContext,
        request: ParsedScheduleRequest,
    ): JsonObject? {
        val answer: JsonObject? = when (request) {
            ParsedScheduleRequest.Places -> handlePlaces(ctx.entry, ctx.directory)
            ParsedScheduleRequest.ListOperations -> handleList(ctx.entry, ctx.directory)
            is ParsedScheduleRequest.History -> handleHistory(request)
            is ParsedScheduleRequest.Save ->
                handleSave(ctx.entry, ctx.directory, ctx.requesterName, request, ctx.policy, ctx.disconnectSignal)
            is ParsedScheduleRequest.Delete ->
                handleDelete(ctx.requesterName, request, ctx.policy, ctx.disconnectSignal)
            is ParsedScheduleRequest.Run ->
                handleRun(ctx.requesterName, request, ctx.policy, ctx.disconnectSignal)
        }
        return answer?.also { ring.record(ctx.requesterId, ctx.requestId, it) }
    }

    private suspend fun handlePlaces(
        entry: DeviceExchangeAccountEntry,
        directory: DeviceExchangeDirectory,
    ): JsonObject {
        val resolved = gateway.resolvePlaces(entry, directory)
        return RemoteScheduleResponderCodec.encodePlacesOk(resolved.map(ResolvedSchedulePlace::place))
    }

    private suspend fun handleList(
        entry: DeviceExchangeAccountEntry,
        directory: DeviceExchangeDirectory,
    ): JsonObject {
        val places = gateway.resolvePlaces(entry, directory)
        val placesByLocalId = places.associate { it.resource.id to it.place }
        val resourcesById = gateway.allResources().associateBy(MediaResource::id)
        val operations = gateway.allOperations()
            .filter { it.operationType in SUPPORTED_ACTIONS }
            .sortedBy(ScheduledOperation::id)
            .map { op -> buildWireOperation(op, resourcesById, placesByLocalId) }
        return RemoteScheduleResponderCodec.encodeListOk(operations)
    }

    private suspend fun handleHistory(request: ParsedScheduleRequest.History): JsonObject {
        val opId = request.operationId.toLongOrNull()
        val op = opId?.let { gateway.operationById(it) }
        return when {
            opId == null || op == null ->
                RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_NOT_FOUND)
            op.operationType !in SUPPORTED_ACTIONS ->
                RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_UNSUPPORTED)
            else -> {
                val allRecords = gateway.readJournal(op.id)
                val runs = allRecords.take(request.limit).map(ScheduleWireMapper::toWireRun)
                RemoteScheduleResponderCodec.encodeHistoryOk(runs, hasMore = allRecords.size > request.limit)
            }
        }
    }

    private suspend fun handleSave(
        entry: DeviceExchangeAccountEntry,
        directory: DeviceExchangeDirectory,
        requesterName: String,
        request: ParsedScheduleRequest.Save,
        policy: RemoteScheduleConsentPolicy,
        disconnectSignal: Flow<Unit>,
    ): JsonObject? {
        val existingResult = loadExistingForSave(request.operationId)
        val places = gateway.resolvePlaces(entry, directory)
        val validation = when {
            existingResult.refusal != null -> SavePlan.Refused(existingResult.refusal)
            else -> prepareSavePlan(existingResult.existing, request.definition, places)
        }
        return when (validation) {
            is SavePlan.Refused -> validation.json
            is SavePlan.Ready -> executeSavePlan(
                validation,
                places,
                requesterName,
                policy,
                disconnectSignal,
            )
        }
    }

    private suspend fun executeSavePlan(
        plan: SavePlan.Ready,
        places: List<ResolvedSchedulePlace>,
        requesterName: String,
        policy: RemoteScheduleConsentPolicy,
        disconnectSignal: Flow<Unit>,
    ): JsonObject? {
        val consent = awaitConsentIfAsked(
            policy = policy,
            requesterName = requesterName,
            promptSpec = plan.promptSpec,
            disconnectSignal = disconnectSignal,
        )
        return when (consent) {
            RemoteScheduleConsentOutcome.DISCONNECTED -> null
            RemoteScheduleConsentOutcome.DECLINED ->
                RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_DECLINED)
            RemoteScheduleConsentOutcome.ACCEPTED -> persistSavePlan(plan, places)
        }
    }

    private suspend fun persistSavePlan(
        plan: SavePlan.Ready,
        places: List<ResolvedSchedulePlace>,
    ): JsonObject {
        val resourcesById = gateway.allResources().associateBy(MediaResource::id)
        val placesByLocalId = places.associate { it.resource.id to it.place }
        val previewId = if (plan.isCreate) "0" else plan.operation.id.toString()
        val previewWire = buildWireOperation(plan.operation, resourcesById, placesByLocalId)
        val previewJson = RemoteScheduleResponderCodec.encodeSaveOk(previewId, previewWire)
        return if (!RemoteScheduleResponderCodec.fitsSizeLimit(previewJson)) {
            RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD)
        } else {
            val savedId = if (plan.isCreate) {
                gateway.upsertOperation(plan.operation)
            } else {
                gateway.updateOperation(plan.operation)
                plan.operation.id
            }
            val savedOp = plan.operation.copy(id = savedId)
            if (savedOp.isEnabled) {
                gateway.scheduleUnlessPaused(savedOp)
            } else {
                gateway.cancelOperation(savedId)
            }
            val wireOp = buildWireOperation(savedOp, resourcesById, placesByLocalId)
            RemoteScheduleResponderCodec.encodeSaveOk(savedId.toString(), wireOp)
        }
    }

    private suspend fun handleDelete(
        requesterName: String,
        request: ParsedScheduleRequest.Delete,
        policy: RemoteScheduleConsentPolicy,
        disconnectSignal: Flow<Unit>,
    ): JsonObject? {
        val opId = request.operationId.toLongOrNull()
        val existing = opId?.let { gateway.operationById(it) }
        val resourcesById = gateway.allResources().associateBy(MediaResource::id)
        return when {
            opId == null || existing == null ->
                RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_NOT_FOUND)
            existing.operationType !in SUPPORTED_ACTIONS ->
                RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_UNSUPPORTED)
            else -> {
                val spec = ScheduleConsentPromptSpec.Delete(
                    action = existing.operationType,
                    sourceName = existing.sourceResourceId?.let { resourcesById[it]?.name }.orEmpty(),
                    destName = existing.targetResourceId?.let { resourcesById[it]?.name },
                )
                when (awaitConsentIfAsked(policy, requesterName, spec, disconnectSignal)) {
                    RemoteScheduleConsentOutcome.DISCONNECTED -> null
                    RemoteScheduleConsentOutcome.DECLINED ->
                        RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_DECLINED)
                    RemoteScheduleConsentOutcome.ACCEPTED -> {
                        gateway.cancelOperation(existing.id)
                        gateway.deleteOperation(existing.id)
                        gateway.clearJournal(existing.id)
                        RemoteScheduleResponderCodec.encodeDeleteOk()
                    }
                }
            }
        }
    }

    private suspend fun handleRun(
        requesterName: String,
        request: ParsedScheduleRequest.Run,
        policy: RemoteScheduleConsentPolicy,
        disconnectSignal: Flow<Unit>,
    ): JsonObject? {
        val opId = request.operationId.toLongOrNull()
        val existing = opId?.let { gateway.operationById(it) }
        val resourcesById = gateway.allResources().associateBy(MediaResource::id)
        return when {
            opId == null || existing == null ->
                RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_NOT_FOUND)
            existing.operationType !in SUPPORTED_ACTIONS ->
                RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_UNSUPPORTED)
            else -> {
                val spec = ScheduleConsentPromptSpec.Run(
                    action = existing.operationType,
                    sourceName = existing.sourceResourceId?.let { resourcesById[it]?.name }.orEmpty(),
                    destName = existing.targetResourceId?.let { resourcesById[it]?.name },
                )
                when (awaitConsentIfAsked(policy, requesterName, spec, disconnectSignal)) {
                    RemoteScheduleConsentOutcome.DISCONNECTED -> null
                    RemoteScheduleConsentOutcome.DECLINED ->
                        RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_DECLINED)
                    RemoteScheduleConsentOutcome.ACCEPTED -> {
                        val running = gateway.isOperationRunning(existing.id)
                        if (!running) gateway.runNow(existing.id)
                        RemoteScheduleResponderCodec.encodeRunOk(started = !running)
                    }
                }
            }
        }
    }

    private suspend fun awaitConsentIfAsked(
        policy: RemoteScheduleConsentPolicy,
        requesterName: String,
        promptSpec: ScheduleConsentPromptSpec,
        disconnectSignal: Flow<Unit>,
    ): RemoteScheduleConsentOutcome = when (policy) {
        RemoteScheduleConsentPolicy.ALWAYS -> RemoteScheduleConsentOutcome.ACCEPTED
        RemoteScheduleConsentPolicy.NEVER -> RemoteScheduleConsentOutcome.DECLINED
        RemoteScheduleConsentPolicy.ASK -> prompter.ask(
            RemoteScheduleConsentDetails(requesterName, gateway.formatPrompt(promptSpec)),
            disconnectSignal,
        )
    }

    private class ExistingLookup(
        val existing: ScheduledOperation? = null,
        val refusal: JsonObject? = null,
    )

    private suspend fun loadExistingForSave(operationId: String?): ExistingLookup {
        val result: ExistingLookup = if (operationId == null) {
            ExistingLookup()
        } else {
            val numericId = operationId.toLongOrNull()
            val found = numericId?.let { gateway.operationById(it) }
            when {
                numericId == null || found == null -> ExistingLookup(
                    refusal = RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_NOT_FOUND),
                )
                found.operationType !in SUPPORTED_ACTIONS -> ExistingLookup(
                    refusal = RemoteScheduleResponderCodec.encodeRefused(
                        RemoteScheduleResponderCodec.REASON_UNSUPPORTED,
                    ),
                )
                else -> ExistingLookup(existing = found)
            }
        }
        return result
    }

    private sealed interface SavePlan {
        class Refused(val json: JsonObject) : SavePlan
        class Ready(
            val operation: ScheduledOperation,
            val isCreate: Boolean,
            val promptSpec: ScheduleConsentPromptSpec,
        ) : SavePlan
    }

    private fun prepareSavePlan(
        existing: ScheduledOperation?,
        patch: ParsedScheduleDefinition,
        places: List<ResolvedSchedulePlace>,
    ): SavePlan {
        val placesByKey = places.associateBy { it.place.deviceId to it.place.resourceId }
        val action = patch.action ?: existing?.operationType
            ?: return SavePlan.Refused(
                RemoteScheduleResponderCodec.encodeRefused(
                    RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD,
                    MEMBER_ACTION,
                ),
            )
        val sourcePlace = resolveLocation(
            parsed = patch.source,
            existingResourceId = existing?.sourceResourceId,
            places = places,
            placesByKey = placesByKey,
            memberPath = MEMBER_SOURCE,
        )
        val destPlace = if (action.usesTarget) {
            resolveLocation(
                parsed = patch.destination,
                existingResourceId = existing?.targetResourceId,
                places = places,
                placesByKey = placesByKey,
                memberPath = MEMBER_DESTINATION,
            )
        } else {
            LocationResolution.Absent
        }
        val locationError = locationValidationError(action, patch, sourcePlace, destPlace)
        return if (locationError != null) {
            SavePlan.Refused(locationError)
        } else {
            buildReadySavePlan(
                existing = existing,
                patch = patch,
                action = action,
                source = (sourcePlace as LocationResolution.Resolved).place,
                dest = (destPlace as? LocationResolution.Resolved)?.place,
            )
        }
    }

    private fun buildReadySavePlan(
        existing: ScheduledOperation?,
        patch: ParsedScheduleDefinition,
        action: ScheduledOpType,
        source: ResolvedSchedulePlace,
        dest: ResolvedSchedulePlace?,
    ): SavePlan {
        val intervalTotal = resolveIntervalTotal(existing, patch)
        val intervalHours = intervalTotal / MINUTES_PER_HOUR
        val intervalMinutes = intervalTotal % MINUTES_PER_HOUR
        val startHour = patch.at?.hour ?: existing?.startTimeHour ?: 0
        val startMinute = patch.at?.minute ?: existing?.startTimeMinute ?: 0
        val baseConditions = existing?.fileConditions ?: ScheduledFileConditions()
        val conditions = patch.conditions?.mergeOnto(baseConditions) ?: baseConditions
        val updated = ScheduledOperation(
            id = existing?.id ?: 0L,
            isEnabled = patch.enabled ?: existing?.isEnabled ?: true,
            sourceResourceId = source.resource.id,
            operationType = action,
            targetResourceId = dest?.resource?.id.takeIf { action.usesTarget },
            fileTypeMask = patch.fileTypeMask ?: existing?.fileTypeMask ?: FileTypeFlags.DEFAULT,
            timeFilter = patch.timeFilter ?: existing?.timeFilter ?: TimeFilter.ALL,
            startTimeHour = startHour,
            startTimeMinute = startMinute,
            intervalHours = intervalHours,
            intervalMinutes = intervalMinutes,
            overwrite = resolveOverwrite(action, existing, patch),
            silentMode = existing?.silentMode ?: false,
            lastRunAt = existing?.lastRunAt,
            nextRunAt = computeNextRunAt(startHour, startMinute, intervalHours, intervalMinutes, nowMs()),
            lastRunStatus = existing?.lastRunStatus,
            workerId = existing?.workerId,
            fileConditions = conditions,
            lastSuccessAt = existing?.lastSuccessAt,
        )
        return SavePlan.Ready(
            operation = updated,
            isCreate = existing == null,
            promptSpec = buildSavePromptSpec(existing, action, source, dest, startHour, startMinute),
        )
    }

    private fun resolveIntervalTotal(existing: ScheduledOperation?, patch: ParsedScheduleDefinition): Int =
        patch.intervalMinutes
            ?: existing?.let { it.intervalHours * MINUTES_PER_HOUR + it.intervalMinutes }
            ?: DEFAULT_INTERVAL_MINUTES

    private fun resolveOverwrite(
        action: ScheduledOpType,
        existing: ScheduledOperation?,
        patch: ParsedScheduleDefinition,
    ): Boolean = if (action == ScheduledOpType.DELETE) false else patch.overwrite ?: existing?.overwrite ?: false

    private fun buildSavePromptSpec(
        existing: ScheduledOperation?,
        action: ScheduledOpType,
        source: ResolvedSchedulePlace,
        dest: ResolvedSchedulePlace?,
        startHour: Int,
        startMinute: Int,
    ): ScheduleConsentPromptSpec = if (existing == null) {
        ScheduleConsentPromptSpec.Create(action, source.place.name, dest?.place?.name, startHour, startMinute)
    } else {
        ScheduleConsentPromptSpec.Update(action, source.place.name, dest?.place?.name)
    }

    private sealed interface LocationResolution {
        data object Absent : LocationResolution
        class Refused(val json: JsonObject) : LocationResolution
        class Resolved(val place: ResolvedSchedulePlace) : LocationResolution
    }

    private fun resolveLocation(
        parsed: ParsedScheduleLocation?,
        existingResourceId: Long?,
        places: List<ResolvedSchedulePlace>,
        placesByKey: Map<Pair<String, String>, ResolvedSchedulePlace>,
        memberPath: String,
    ): LocationResolution = if (parsed != null) {
        val found = placesByKey[parsed.deviceId to parsed.resourceId]
        when {
            found == null -> LocationResolution.Refused(
                RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_NOT_FOUND, memberPath),
            )
            found.pinRequired -> LocationResolution.Refused(
                RemoteScheduleResponderCodec.encodeRefused(
                    RemoteScheduleResponderCodec.REASON_PIN_REQUIRED,
                    memberPath,
                ),
            )
            else -> LocationResolution.Resolved(found)
        }
    } else {
        val existingPlace = existingResourceId?.let { id -> places.firstOrNull { it.resource.id == id } }
        when {
            existingPlace == null -> LocationResolution.Refused(
                RemoteScheduleResponderCodec.encodeRefused(RemoteScheduleResponderCodec.REASON_NOT_FOUND, memberPath),
            )
            existingPlace.pinRequired -> LocationResolution.Refused(
                RemoteScheduleResponderCodec.encodeRefused(
                    RemoteScheduleResponderCodec.REASON_PIN_REQUIRED,
                    memberPath,
                ),
            )
            else -> LocationResolution.Resolved(existingPlace)
        }
    }

    private fun locationValidationError(
        action: ScheduledOpType,
        patch: ParsedScheduleDefinition,
        sourcePlace: LocationResolution,
        destPlace: LocationResolution,
    ): JsonObject? {
        val sourceResolved = (sourcePlace as? LocationResolution.Resolved)?.place
        val destResolved = (destPlace as? LocationResolution.Resolved)?.place
        return when {
            sourcePlace is LocationResolution.Refused -> sourcePlace.json
            destPlace is LocationResolution.Refused -> destPlace.json
            (action == ScheduledOpType.MOVE || action == ScheduledOpType.DELETE) &&
                sourceResolved?.place?.readOnly == true ->
                RemoteScheduleResponderCodec.encodeRefused(
                    RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD,
                    MEMBER_SOURCE,
                )
            action.usesTarget && destResolved == null ->
                RemoteScheduleResponderCodec.encodeRefused(
                    RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD,
                    MEMBER_DESTINATION,
                )
            action.usesTarget && destResolved?.place?.readOnly == true ->
                RemoteScheduleResponderCodec.encodeRefused(
                    RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD,
                    MEMBER_DESTINATION,
                )
            !action.usesTarget && patch.destination != null ->
                RemoteScheduleResponderCodec.encodeRefused(
                    RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD,
                    MEMBER_DESTINATION,
                )
            else -> null
        }
    }

    private suspend fun buildWireOperation(
        op: ScheduledOperation,
        resourcesById: Map<Long, MediaResource>,
        placesByLocalId: Map<Long, RemoteSchedulePlace>,
    ): RemoteScheduleOperation {
        val latest = gateway.readJournal(op.id).firstOrNull()
        val running = gateway.isOperationRunning(op.id)
        return ScheduleWireMapper.toWireOperation(op, resourcesById, placesByLocalId, latest, running)
    }

    private fun recordAndReturn(requesterId: String, requestId: String, response: JsonObject): JsonObject {
        ring.record(requesterId, requestId, response)
        return response
    }

    private companion object {
        const val MINUTES_PER_HOUR = 60
        const val DEFAULT_INTERVAL_MINUTES = 60
        const val MEMBER_ACTION = "definition.action"
        const val MEMBER_SOURCE = "definition.source"
        const val MEMBER_DESTINATION = "definition.destination"
        val SUPPORTED_ACTIONS = setOf(
            ScheduledOpType.COPY,
            ScheduledOpType.MOVE,
            ScheduledOpType.DELETE,
            ScheduledOpType.ARCHIVE,
        )
    }
}

private object ScheduleWireMapper {

    private const val MINUTES_PER_HOUR = 60
    private const val DEFAULT_INTERVAL_MINUTES = 15
    private const val UNKNOWN_LOCATION = "?"

    fun toWireOperation(
        op: ScheduledOperation,
        resourcesById: Map<Long, MediaResource>,
        placesByLocalId: Map<Long, RemoteSchedulePlace>,
        latestRecord: ScheduledRunRecord?,
        running: Boolean,
    ): RemoteScheduleOperation {
        val action = toWireAction(op.operationType)
        val definition = RemoteScheduleDefinition(
            enabled = op.isEnabled,
            action = action,
            source = toWireLocation(op.sourceResourceId, resourcesById, placesByLocalId),
            destination = if (action.requiresDestination) {
                toWireLocation(op.targetResourceId, resourcesById, placesByLocalId)
            } else {
                null
            },
            fileTypes = toWireFileTypes(op.fileTypeMask),
            timeFilter = toWireTimeFilter(op.timeFilter),
            conditions = toWireConditions(op.fileConditions),
            at = RemoteScheduleTimeOfDay(op.startTimeHour, op.startTimeMinute),
            intervalMinutes = (op.intervalHours * MINUTES_PER_HOUR + op.intervalMinutes)
                .coerceAtLeast(DEFAULT_INTERVAL_MINUTES),
            conflict = if (action.supportsConflict) {
                if (op.overwrite) RemoteScheduleConflict.OVERWRITE else RemoteScheduleConflict.SKIP
            } else {
                null
            },
        )
        val missingResource = op.sourceResourceId?.let(resourcesById::get) == null ||
            (op.operationType.usesTarget && op.targetResourceId?.let(resourcesById::get) == null)
        val halt = resolveHalt(op, missingResource)
        val state = RemoteScheduleState(
            lastRunAt = op.lastRunAt?.let(::toIsoUtc),
            lastSuccessAt = op.lastSuccessAt?.let(::toIsoUtc),
            nextRunAt = op.nextRunAt?.let(::toIsoUtc),
            lastOutcome = toLastOutcome(op.lastRunStatus),
            lastFileCount = latestRecord?.filesProcessed ?: 0,
            lastFailedCount = if (latestRecord?.outcome == ScheduledRunOutcome.ERROR) 1 else 0,
            running = running,
            halt = halt,
            haltReason = resolveHaltReason(halt, missingResource, latestRecord),
        )
        return RemoteScheduleOperation(op.id.toString(), definition, state)
    }

    fun toWireRun(record: ScheduledRunRecord): RemoteScheduleRun = RemoteScheduleRun(
        startedAt = toIsoUtc(record.startedAt),
        finishedAt = toIsoUtc(record.finishedAt),
        trigger = RemoteScheduleTrigger.SCHEDULE,
        outcome = when (record.outcome) {
            ScheduledRunOutcome.OK -> RemoteScheduleRunOutcome.OK
            ScheduledRunOutcome.SKIPPED -> RemoteScheduleRunOutcome.SKIPPED
            ScheduledRunOutcome.ERROR -> if (
                record.reason == ScheduledRunReason.PIN_REFUSED ||
                record.reason == ScheduledRunReason.PERMISSION_REQUIRED
            ) {
                RemoteScheduleRunOutcome.REFUSED
            } else {
                RemoteScheduleRunOutcome.FAILED
            }
        },
        files = record.filesProcessed,
        failed = if (record.outcome == ScheduledRunOutcome.ERROR) 1 else 0,
        reason = if (record.outcome == ScheduledRunOutcome.OK) null else toWireReason(record.reason),
    )

    private fun toWireLocation(
        resourceId: Long?,
        resourcesById: Map<Long, MediaResource>,
        placesByLocalId: Map<Long, RemoteSchedulePlace>,
    ): RemoteScheduleLocation {
        val place = resourceId?.let(placesByLocalId::get)
        val local = resourceId?.let(resourcesById::get)
        return when {
            place != null -> RemoteScheduleLocation.Resource(place.deviceId, place.resourceId)
            local != null -> RemoteScheduleLocation.LocalDisplay(local.name)
            else -> RemoteScheduleLocation.LocalDisplay(UNKNOWN_LOCATION)
        }
    }

    private fun toWireAction(type: ScheduledOpType): RemoteScheduleAction = when (type) {
        ScheduledOpType.COPY -> RemoteScheduleAction.COPY
        ScheduledOpType.MOVE -> RemoteScheduleAction.MOVE
        ScheduledOpType.DELETE -> RemoteScheduleAction.DELETE
        ScheduledOpType.ARCHIVE -> RemoteScheduleAction.ARCHIVE
        else -> RemoteScheduleAction.COPY
    }

    private fun toWireFileTypes(mask: Int): Set<RemoteScheduleFileType> =
        if (FileTypeFlags.isAllFiles(mask) || mask == 0) {
            emptySet()
        } else {
            buildSet {
                if (FileTypeFlags.hasImages(mask)) add(RemoteScheduleFileType.IMAGES)
                if (FileTypeFlags.hasAudio(mask)) add(RemoteScheduleFileType.AUDIO)
                if (FileTypeFlags.hasVideo(mask)) add(RemoteScheduleFileType.VIDEO)
                if (FileTypeFlags.hasDocuments(mask)) add(RemoteScheduleFileType.DOCUMENTS)
            }
        }

    private fun toWireTimeFilter(filter: TimeFilter): RemoteScheduleTimeFilter = when (filter) {
        TimeFilter.ALL -> RemoteScheduleTimeFilter.ALL
        TimeFilter.SINCE_LAST -> RemoteScheduleTimeFilter.SINCE_LAST_RUN
        TimeFilter.LAST_HOUR -> RemoteScheduleTimeFilter.LAST_HOUR
        TimeFilter.LAST_DAY -> RemoteScheduleTimeFilter.LAST_DAY
    }

    private fun toWireConditions(conditions: ScheduledFileConditions): RemoteScheduleConditions? =
        if (conditions.isEmpty) {
            null
        } else {
            RemoteScheduleConditions(
                nameMask = conditions.nameMask,
                minAgeHours = conditions.minAgeHours,
                maxAgeHours = conditions.maxAgeHours,
                minSizeBytes = conditions.minSizeBytes,
                maxSizeBytes = conditions.maxSizeBytes,
            )
        }

    private fun toLastOutcome(status: String?): RemoteScheduleRunOutcome = when {
        status == null -> RemoteScheduleRunOutcome.NONE
        status == ScheduledRunStatus.OK -> RemoteScheduleRunOutcome.OK
        status.startsWith(ScheduledRunStatus.SKIPPED_PREFIX) -> RemoteScheduleRunOutcome.SKIPPED
        else -> RemoteScheduleRunOutcome.FAILED
    }

    private fun resolveHalt(op: ScheduledOperation, missingResource: Boolean): RemoteScheduleHalt = when {
        missingResource -> RemoteScheduleHalt.RESOURCE_REMOVED
        !op.isEnabled && op.lastRunStatus?.startsWith(ScheduledRunStatus.ERROR_PREFIX) == true ->
            RemoteScheduleHalt.STOPPED
        else -> RemoteScheduleHalt.NONE
    }

    private fun resolveHaltReason(
        halt: RemoteScheduleHalt,
        missingResource: Boolean,
        latestRecord: ScheduledRunRecord?,
    ): RemoteScheduleReason? = when (halt) {
        RemoteScheduleHalt.NONE -> null
        RemoteScheduleHalt.RESOURCE_REMOVED ->
            if (missingResource) RemoteScheduleReason.RESOURCE_REMOVED else toWireReason(latestRecord?.reason)
        RemoteScheduleHalt.STOPPED ->
            if (latestRecord?.outcome != ScheduledRunOutcome.OK) toWireReason(latestRecord?.reason) else null
    }

    private fun toWireReason(reason: ScheduledRunReason?): RemoteScheduleReason? = when (reason) {
        ScheduledRunReason.SOURCE_MISSING -> RemoteScheduleReason.SOURCE_MISSING
        ScheduledRunReason.SOURCE_UNREACHABLE -> RemoteScheduleReason.SOURCE_UNREACHABLE
        ScheduledRunReason.SOURCE_READ_ONLY -> RemoteScheduleReason.SOURCE_DENIED
        ScheduledRunReason.TARGET_UNAVAILABLE -> RemoteScheduleReason.DESTINATION_MISSING
        ScheduledRunReason.TARGET_UNREACHABLE -> RemoteScheduleReason.DESTINATION_UNREACHABLE
        ScheduledRunReason.TARGET_READ_ONLY -> RemoteScheduleReason.DESTINATION_DENIED
        ScheduledRunReason.SOURCE_DELETED,
        ScheduledRunReason.TARGET_DELETED,
        -> RemoteScheduleReason.RESOURCE_REMOVED
        ScheduledRunReason.PIN_REFUSED -> RemoteScheduleReason.PIN_REQUIRED
        ScheduledRunReason.PERMISSION_REQUIRED -> RemoteScheduleReason.PERMISSION_REQUIRED
        ScheduledRunReason.FILL_NO_FREE_SPACE -> RemoteScheduleReason.DISK_FULL
        else -> null
    }

    private fun toIsoUtc(epochMillis: Long): String = Instant.ofEpochMilli(epochMillis).toString()
}

private class AndroidScheduleResponderGateway(
    private val context: Context,
    private val consentStore: RemoteScheduleConsentStore,
    private val placeResolver: RemoteSchedulePlaceResolver,
    private val operationRepository: ScheduledOperationRepository,
    private val journalRepository: ScheduledRunJournalRepository,
    private val resourceRepository: ResourceRepository,
    private val scheduler: WorkManagerScheduler,
) : ScheduleResponderGateway {

    override suspend fun consentPolicy(): RemoteScheduleConsentPolicy = consentStore.snapshot()

    override suspend fun resolvePlaces(
        entry: DeviceExchangeAccountEntry,
        directory: DeviceExchangeDirectory,
    ): List<ResolvedSchedulePlace> = placeResolver.resolve(entry, directory)

    override suspend fun allResources(): List<MediaResource> = resourceRepository.getAllResourcesSync()

    override suspend fun allOperations(): List<ScheduledOperation> = operationRepository.getAll().first()

    override suspend fun operationById(id: Long): ScheduledOperation? = operationRepository.getById(id)

    override suspend fun upsertOperation(operation: ScheduledOperation): Long =
        operationRepository.upsert(operation)

    override suspend fun updateOperation(operation: ScheduledOperation) {
        operationRepository.update(operation)
    }

    override suspend fun deleteOperation(id: Long) {
        operationRepository.deleteById(id)
    }

    override suspend fun readJournal(id: Long): List<ScheduledRunRecord> = journalRepository.read(id)

    override suspend fun clearJournal(id: Long) {
        journalRepository.clear(id)
    }

    override suspend fun isOperationRunning(id: Long): Boolean = scheduler.isOperationRunning(id)

    override suspend fun scheduleUnlessPaused(operation: ScheduledOperation) {
        scheduler.scheduleOperationUnlessPaused(operation)
    }

    override fun cancelOperation(id: Long) {
        scheduler.cancelOperation(id)
    }

    override fun runNow(id: Long) {
        scheduler.runNow(id)
    }

    override fun formatPrompt(spec: ScheduleConsentPromptSpec): String = when (spec) {
        is ScheduleConsentPromptSpec.Create -> if (spec.destName == null) {
            context.getString(
                R.string.remote_schedule_consent_save_create_delete,
                actionLabel(spec.action),
                spec.sourceName,
                formatClock(spec.hour, spec.minute),
            )
        } else {
            context.getString(
                R.string.remote_schedule_consent_save_create,
                actionLabel(spec.action),
                spec.sourceName,
                spec.destName,
                formatClock(spec.hour, spec.minute),
            )
        }
        is ScheduleConsentPromptSpec.Update -> context.getString(
            R.string.remote_schedule_consent_save_update,
            actionLabel(spec.action),
            formatRoute(spec.sourceName, spec.destName),
        )
        is ScheduleConsentPromptSpec.Delete -> context.getString(
            R.string.remote_schedule_consent_delete,
            actionLabel(spec.action),
            formatRoute(spec.sourceName, spec.destName),
        )
        is ScheduleConsentPromptSpec.Run -> context.getString(
            R.string.remote_schedule_consent_run,
            actionLabel(spec.action),
            formatRoute(spec.sourceName, spec.destName),
        )
    }

    private fun actionLabel(action: ScheduledOpType): String = context.getString(
        when (action) {
            ScheduledOpType.COPY -> R.string.scheduled_ops_op_copy
            ScheduledOpType.MOVE -> R.string.scheduled_ops_op_move
            ScheduledOpType.DELETE -> R.string.scheduled_ops_op_delete
            ScheduledOpType.ARCHIVE -> R.string.scheduled_ops_op_archive
            else -> R.string.scheduled_ops_op_copy
        },
    )

    private fun formatRoute(source: String, dest: String?): String =
        if (dest.isNullOrBlank()) source else "$source -> $dest"

    private fun formatClock(hour: Int, minute: Int): String =
        String.format(Locale.US, "%02d:%02d", hour, minute)
}
