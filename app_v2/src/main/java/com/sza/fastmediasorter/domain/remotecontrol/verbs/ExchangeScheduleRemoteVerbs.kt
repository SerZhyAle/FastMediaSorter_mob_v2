package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.TimeFilter
import com.sza.fastmediasorter.domain.model.computeNextRunAt
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbArg
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbExit
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbManifest
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbReturn
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.domain.repository.ScheduledRunJournalRepository
import com.sza.fastmediasorter.domain.usecase.DeleteScheduledOperationUseCase
import com.sza.fastmediasorter.domain.usecase.GetScheduledOperationsLogUseCase
import com.sza.fastmediasorter.domain.usecase.UpsertScheduledOperationUseCase
import com.sza.fastmediasorter.ui.scheduledops.ScheduledLogEntryParser
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import kotlinx.coroutines.flow.first
import java.time.Instant
import java.util.Locale
import javax.inject.Inject

/** `schedule list` (REMOTE-CONTROL 0.15 rule 29). */
class ScheduleListRemoteVerb @Inject constructor(
    private val operations: ScheduledOperationRepository,
    private val resources: ResourceRepository,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_schedule_list)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val list = operations.getAll().first()
        val names = resources.getAllResourcesSync().associate { it.id to it.name }
        val items = JsonArray().apply {
            list.forEach { op ->
                val intervalMinutes = op.intervalHours * MINUTES_PER_HOUR + op.intervalMinutes
                val startTime = String.format(Locale.US, "%02d:%02d", op.startTimeHour, op.startTimeMinute)
                add(
                    JsonObject().apply {
                        addProperty("id", op.id)
                        addProperty("enabled", op.isEnabled)
                        addProperty("type", op.operationType.name.lowercase(Locale.ROOT))
                        addProperty("source", op.sourceResourceId?.let { names[it] ?: "#$it" }.orEmpty())
                        addProperty("target", op.targetResourceId?.let { names[it] ?: "#$it" }.orEmpty())
                        addProperty("intervalMinutes", intervalMinutes)
                        addProperty("startTime", startTime)
                        addProperty("lastRunStatus", op.lastRunStatus.orEmpty())
                        addProperty(
                            "nextRunAt",
                            op.nextRunAt?.let { Instant.ofEpochMilli(it).toString() }.orEmpty(),
                        )
                    },
                )
            }
        }
        return RemoteCommandAnswer.done(
            JsonObject().apply {
                addProperty("count", list.size)
                add("schedules", items)
            },
        )
    }

    companion object {
        private const val MINUTES_PER_HOUR = 60

        val SPEC = RemoteVerbSpec(
            name = "schedule list",
            summary = "List the scheduled operations configured on this device.",
            riskClass = RemoteRiskClass.READS_USER_DATA,
            confirm = RemoteConfirm.GRANT,
            returns = listOf(
                RemoteVerbReturn("count", RemoteArgKind.INT, "number of scheduled tasks"),
                RemoteVerbReturn("schedules", RemoteArgKind.STRING, "JSON array of scheduled tasks"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

/** `schedule history` (REMOTE-CONTROL 0.15 rule 29). */
class ScheduleHistoryRemoteVerb @Inject constructor(
    private val journal: ScheduledRunJournalRepository,
    private val getLog: GetScheduledOperationsLogUseCase,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_schedule_history)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val rawLimit = args.get(ARG_LIMIT)?.asInt ?: DEFAULT_LIMIT
        val id = args.get(ARG_ID)?.asLong
        val invalid = rawLimit !in MIN_LIMIT..MAX_LIMIT || (id != null && id <= 0L)
        return if (invalid) {
            RemoteCommandAnswer.badArgument()
        } else {
            val entries = readEntries(id, rawLimit)
            RemoteCommandAnswer.done(
                JsonObject().apply {
                    id?.let { addProperty("id", it) }
                    addProperty("count", entries.size)
                    add("entries", JsonArray().apply { entries.forEach(::add) })
                },
            )
        }
    }

    private suspend fun readEntries(id: Long?, limit: Int): List<JsonObject> = if (id != null) {
        journal.read(id).take(limit).map { record ->
            JsonObject().apply {
                addProperty("startedAt", Instant.ofEpochMilli(record.startedAt).toString())
                addProperty("finishedAt", Instant.ofEpochMilli(record.finishedAt).toString())
                addProperty("outcome", record.outcome.name)
                addProperty("filesProcessed", record.filesProcessed)
                record.message?.let { addProperty("message", it) }
            }
        }
    } else {
        ScheduledLogEntryParser.parse(getLog()).takeLast(limit).asReversed().map { entry ->
            JsonObject().apply {
                entry.timestamp?.let { addProperty("timestamp", it) }
                entry.operation?.let { addProperty("operation", it) }
                entry.source?.let { addProperty("source", it) }
                entry.target?.let { addProperty("target", it) }
                addProperty("message", entry.message)
            }
        }
    }

    companion object {
        private const val ARG_ID = "id"
        private const val ARG_LIMIT = "limit"
        private const val MIN_LIMIT = 1
        private const val MAX_LIMIT = 50
        private const val DEFAULT_LIMIT = 20

        val SPEC = RemoteVerbSpec(
            name = "schedule history",
            summary = "Read the recent run history of one scheduled task or all of them.",
            riskClass = RemoteRiskClass.READS_USER_DATA,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(
                    name = ARG_ID,
                    kind = RemoteArgKind.INT,
                    description = "optional schedule id; omit for the recent combined log",
                    required = false,
                ),
                RemoteVerbArg(
                    name = ARG_LIMIT,
                    kind = RemoteArgKind.INT,
                    description = "maximum entries to return (1 to 50)",
                    required = false,
                ),
            ),
            returns = listOf(
                RemoteVerbReturn("count", RemoteArgKind.INT, "number of returned history entries"),
                RemoteVerbReturn("entries", RemoteArgKind.STRING, "JSON array of history entries"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

/** `schedule run` (REMOTE-CONTROL 0.15 rule 29): enqueues one scheduled operation right away. */
class ScheduleRunRemoteVerb @Inject constructor(
    private val operations: ScheduledOperationRepository,
    private val resources: ResourceRepository,
    private val scheduler: WorkManagerScheduler,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String {
        val id = args.get(ARG_ID)?.asLong ?: 0L
        return context.getString(R.string.remote_command_verb_schedule_run_id, id)
    }

    override suspend fun describeForPrompt(context: Context, args: JsonObject): String {
        val id = args.get(ARG_ID)?.asLong ?: 0L
        val summary = describeScheduledOperation(context, id, operations, resources)
        return if (summary != null) {
            context.getString(R.string.remote_command_verb_schedule_run_task, summary)
        } else {
            describe(context, args)
        }
    }

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val id = args.get(ARG_ID)?.asLong?.takeIf { it > 0L }
        val exists = id != null && operations.getById(id) != null
        return when {
            id == null -> RemoteCommandAnswer.badArgument()
            !exists -> RemoteCommandAnswer.targetMissing()
            else -> {
                scheduler.runNow(id)
                RemoteCommandAnswer(
                    status = RemoteCommandAnswer.STATUS_ACCEPTED,
                    exit = RemoteCommandAnswer.EXIT_OK,
                    data = JsonObject().apply {
                        addProperty("id", id)
                        addProperty("queued", true)
                    },
                )
            }
        }
    }

    companion object {
        private const val ARG_ID = "id"

        val SPEC = RemoteVerbSpec(
            name = "schedule run",
            summary = "Queue a scheduled operation to run now.",
            riskClass = RemoteRiskClass.WRITES_USER_DATA,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(
                    name = ARG_ID,
                    kind = RemoteArgKind.INT,
                    description = "id of the scheduled operation to run now",
                    required = true,
                ),
            ),
            returns = listOf(
                RemoteVerbReturn("id", RemoteArgKind.INT, "id of the queued schedule"),
                RemoteVerbReturn("queued", RemoteArgKind.BOOL, "whether the immediate run was queued"),
            ),
            idempotent = false,
            exitCodes = listOf(
                RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "the run was queued"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_NOT_READY, "no schedule with this id exists"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

/** `schedule add` (REMOTE-CONTROL 0.15 rule 29): adds a new scheduled operation after confirmation on device. */
class ScheduleAddRemoteVerb @Inject constructor(
    private val upsertOperation: UpsertScheduledOperationUseCase,
    private val resources: ResourceRepository,
    private val scheduler: WorkManagerScheduler,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String {
        val type = args.get(ARG_TYPE)?.asString.orEmpty()
        return context.getString(R.string.remote_command_verb_schedule_add_desc, type)
    }

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val parsed = parseAddRequest(args)
        return if (parsed == null) {
            RemoteCommandAnswer.badArgument()
        } else {
            createSchedule(parsed)
        }
    }

    private fun parseAddRequest(args: JsonObject): AddScheduleRequest? {
        val opType = parseOpType(args.get(ARG_TYPE)?.asString)
        val sourceId = args.get(ARG_SOURCE_ID)?.asLong?.takeIf { it > 0L }
        if (opType == null || sourceId == null) return null
        val targetId = args.get(ARG_TARGET_ID)?.asLong
        val intervalMinutes = args.get(ARG_INTERVAL_MINUTES)?.asInt ?: DEFAULT_INTERVAL_MINUTES
        val startHour = args.get(ARG_START_HOUR)?.asInt ?: 0
        val startMinute = args.get(ARG_START_MINUTE)?.asInt ?: 0
        val overwrite = args.get(ARG_OVERWRITE)?.asBoolean ?: false
        val targetValid = !opType.usesTarget || (targetId != null && targetId > 0L)
        val rangesValid = intervalMinutes in MIN_INTERVAL_MINUTES..MAX_INTERVAL_MINUTES &&
            startHour in 0..MAX_HOUR && startMinute in 0..MAX_MINUTE
        return if (targetValid && rangesValid) {
            AddScheduleRequest(
                opType,
                sourceId,
                targetId,
                intervalMinutes,
                startHour,
                startMinute,
                overwrite,
            )
        } else {
            null
        }
    }

    private suspend fun createSchedule(req: AddScheduleRequest): RemoteCommandAnswer {
        val sourceMissing = resources.getResourceById(req.sourceId) == null
        val targetMissing = req.opType.usesTarget &&
            resources.getResourceById(requireNotNull(req.targetId)) == null
        if (sourceMissing || targetMissing) return RemoteCommandAnswer.targetMissing()

        val hours = req.intervalMinutes / MINUTES_PER_HOUR
        val minutes = req.intervalMinutes % MINUTES_PER_HOUR
        val now = System.currentTimeMillis()
        val operation = ScheduledOperation(
            isEnabled = true,
            sourceResourceId = req.sourceId,
            operationType = req.opType,
            targetResourceId = if (req.opType.usesTarget) req.targetId else null,
            timeFilter = TimeFilter.ALL,
            startTimeHour = req.startHour,
            startTimeMinute = req.startMinute,
            intervalHours = hours,
            intervalMinutes = minutes,
            overwrite = req.overwrite,
            nextRunAt = computeNextRunAt(req.startHour, req.startMinute, hours, minutes, now),
        )
        val savedId = upsertOperation(operation)
        scheduler.scheduleOperationUnlessPaused(operation.copy(id = savedId))
        return RemoteCommandAnswer.done(
            JsonObject().apply {
                addProperty("id", savedId)
                addProperty("type", req.opType.name.lowercase(Locale.ROOT))
            },
        )
    }

    private data class AddScheduleRequest(
        val opType: ScheduledOpType,
        val sourceId: Long,
        val targetId: Long?,
        val intervalMinutes: Int,
        val startHour: Int,
        val startMinute: Int,
        val overwrite: Boolean,
    )

    private fun parseOpType(raw: String?): ScheduledOpType? = when (raw) {
        TYPE_COPY -> ScheduledOpType.COPY
        TYPE_MOVE -> ScheduledOpType.MOVE
        TYPE_DELETE -> ScheduledOpType.DELETE
        TYPE_ARCHIVE -> ScheduledOpType.ARCHIVE
        else -> null
    }

    companion object {
        private const val ARG_TYPE = "type"
        private const val ARG_SOURCE_ID = "sourceId"
        private const val ARG_TARGET_ID = "targetId"
        private const val ARG_INTERVAL_MINUTES = "intervalMinutes"
        private const val ARG_START_HOUR = "startHour"
        private const val ARG_START_MINUTE = "startMinute"
        private const val ARG_OVERWRITE = "overwrite"

        private const val TYPE_COPY = "copy"
        private const val TYPE_MOVE = "move"
        private const val TYPE_DELETE = "delete"
        private const val TYPE_ARCHIVE = "archive"

        private const val MINUTES_PER_HOUR = 60
        private const val MIN_INTERVAL_MINUTES = 15
        private const val MAX_INTERVAL_MINUTES = 86_400
        private const val DEFAULT_INTERVAL_MINUTES = 60
        private const val MAX_HOUR = 23
        private const val MAX_MINUTE = 59

        val SPEC = RemoteVerbSpec(
            name = "schedule add",
            summary = "Create a scheduled file operation after the person on the device confirms it.",
            riskClass = RemoteRiskClass.WRITES_USER_DATA,
            confirm = RemoteConfirm.DEVICE,
            args = listOf(
                RemoteVerbArg(
                    name = ARG_TYPE,
                    kind = RemoteArgKind.ENUM,
                    description = "operation kind: copy, move, delete or archive",
                    required = true,
                    values = listOf(TYPE_COPY, TYPE_MOVE, TYPE_DELETE, TYPE_ARCHIVE),
                ),
                RemoteVerbArg(
                    name = ARG_SOURCE_ID,
                    kind = RemoteArgKind.INT,
                    description = "id of the source resource",
                    required = true,
                ),
                RemoteVerbArg(
                    name = ARG_TARGET_ID,
                    kind = RemoteArgKind.INT,
                    description = "id of the destination resource for copy, move or archive",
                    required = false,
                ),
                RemoteVerbArg(
                    name = ARG_INTERVAL_MINUTES,
                    kind = RemoteArgKind.INT,
                    description = "repeat interval in minutes (15 to 86400)",
                    required = false,
                ),
                RemoteVerbArg(
                    name = ARG_START_HOUR,
                    kind = RemoteArgKind.INT,
                    description = "start hour (0 to 23)",
                    required = false,
                ),
                RemoteVerbArg(
                    name = ARG_START_MINUTE,
                    kind = RemoteArgKind.INT,
                    description = "start minute (0 to 59)",
                    required = false,
                ),
                RemoteVerbArg(
                    name = ARG_OVERWRITE,
                    kind = RemoteArgKind.BOOL,
                    description = "true to overwrite existing files at the target",
                    required = false,
                ),
            ),
            returns = listOf(
                RemoteVerbReturn("id", RemoteArgKind.INT, "id of the created schedule"),
                RemoteVerbReturn("type", RemoteArgKind.STRING, "created operation kind"),
            ),
            idempotent = false,
            exitCodes = listOf(
                RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "the schedule was added"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_NOT_READY, "source or target resource was not found"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

/** `schedule remove` (REMOTE-CONTROL 0.15 rule 29): removes a schedule after confirmation on device. */
class ScheduleRemoveRemoteVerb @Inject constructor(
    private val operations: ScheduledOperationRepository,
    private val resources: ResourceRepository,
    private val deleteOperation: DeleteScheduledOperationUseCase,
    private val scheduler: WorkManagerScheduler,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String {
        val id = args.get(ARG_ID)?.asLong ?: 0L
        return context.getString(R.string.remote_command_verb_schedule_remove_id, id)
    }

    override suspend fun describeForPrompt(context: Context, args: JsonObject): String {
        val id = args.get(ARG_ID)?.asLong ?: 0L
        val summary = describeScheduledOperation(context, id, operations, resources)
        return if (summary != null) {
            context.getString(R.string.remote_command_verb_schedule_remove_task, summary)
        } else {
            describe(context, args)
        }
    }

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val id = args.get(ARG_ID)?.asLong?.takeIf { it > 0L }
        val exists = id != null && operations.getById(id) != null
        return when {
            id == null -> RemoteCommandAnswer.badArgument()
            !exists -> RemoteCommandAnswer.targetMissing()
            else -> {
                scheduler.cancelOperation(id)
                deleteOperation(id)
                RemoteCommandAnswer.done(
                    JsonObject().apply {
                        addProperty("removedId", id)
                    },
                )
            }
        }
    }

    companion object {
        private const val ARG_ID = "id"

        val SPEC = RemoteVerbSpec(
            name = "schedule remove",
            summary = "Remove a scheduled operation after the person on the device confirms it.",
            riskClass = RemoteRiskClass.WRITES_USER_DATA,
            confirm = RemoteConfirm.DEVICE,
            args = listOf(
                RemoteVerbArg(
                    name = ARG_ID,
                    kind = RemoteArgKind.INT,
                    description = "id of the scheduled operation to remove",
                    required = true,
                ),
            ),
            returns = listOf(
                RemoteVerbReturn("removedId", RemoteArgKind.INT, "id of the removed schedule"),
            ),
            idempotent = false,
            exitCodes = listOf(
                RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "the schedule was removed"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_NOT_READY, "no schedule with this id exists"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

private suspend fun describeScheduledOperation(
    context: Context,
    id: Long,
    operations: ScheduledOperationRepository,
    resources: ResourceRepository,
): String? {
    val op = if (id > 0L) operations.getById(id) else null
    return op?.let {
        val opLabel = context.getString(scheduledOpLabelRes(it.operationType))
        val source = if (it.operationType == ScheduledOpType.WATCH_MESSAGE) {
            it.watchTitle
        } else {
            it.sourceResourceId?.let { srcId -> resources.getResourceById(srcId)?.name }
        } ?: context.getString(R.string.scheduled_op_unknown_resource)
        val route = if (it.operationType.usesTarget) {
            val target = it.targetResourceId?.let { dstId -> resources.getResourceById(dstId)?.name }
                ?: context.getString(R.string.scheduled_op_unknown_resource)
            "$source -> $target"
        } else {
            source
        }
        val startTime = String.format(Locale.US, "%02d:%02d", it.startTimeHour, it.startTimeMinute)
        val interval = when {
            it.intervalHours > 0 && it.intervalMinutes > 0 ->
                context.getString(R.string.scheduled_op_interval_hm, it.intervalHours, it.intervalMinutes)
            it.intervalHours > 0 -> context.getString(R.string.scheduled_op_interval_h, it.intervalHours)
            else -> context.getString(R.string.scheduled_op_interval_m, it.intervalMinutes)
        }
        val schedule = context.getString(R.string.scheduled_op_schedule_summary, startTime, interval)
        "$opLabel: $route, $schedule"
    }
}

private fun scheduledOpLabelRes(type: ScheduledOpType): Int = when (type) {
    ScheduledOpType.COPY -> R.string.scheduled_ops_op_copy
    ScheduledOpType.MOVE -> R.string.scheduled_ops_op_move
    ScheduledOpType.DELETE -> R.string.scheduled_ops_op_delete
    ScheduledOpType.ARCHIVE -> R.string.scheduled_ops_op_archive
    ScheduledOpType.WATCH_MESSAGE -> R.string.scheduled_ops_op_watch_message
    ScheduledOpType.FILL_FREE_SPACE -> R.string.scheduled_ops_op_fill
    ScheduledOpType.AUTO_SORT_RULES -> R.string.scheduled_ops_op_auto_sort_rules
}
