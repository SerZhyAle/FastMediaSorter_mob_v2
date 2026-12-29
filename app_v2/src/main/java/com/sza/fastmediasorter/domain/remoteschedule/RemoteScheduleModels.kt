package com.sza.fastmediasorter.domain.remoteschedule

import com.sza.fastmediasorter.domain.model.ExchangeDiagnosis
import com.sza.fastmediasorter.domain.model.ExchangeMessage

/** Wire action of a remote schedule definition (`DEVICE-EXCHANGE` 1.15 item `FS`). */
enum class RemoteScheduleAction(val wire: String) {
    COPY("copy"),
    MOVE("move"),
    DELETE("delete"),
    ARCHIVE("archive"),
    BACKUP("backup"),
    ;

    val requiresDestination: Boolean get() = this != DELETE
    val supportsFilters: Boolean get() = this != BACKUP
    val supportsConflict: Boolean get() = this == COPY || this == MOVE || this == ARCHIVE
    val writesToSource: Boolean get() = this == MOVE || this == DELETE

    companion object {
        fun fromWire(value: String?): RemoteScheduleAction? = entries.firstOrNull { it.wire == value }
    }
}

/** Conflict resolution mode (`DEVICE-EXCHANGE` 1.15 item `FS`). */
enum class RemoteScheduleConflict(val wire: String) {
    SKIP("skip"),
    OVERWRITE("overwrite"),
    KEEP_BOTH("keep-both"),
    ;

    companion object {
        fun fromWire(value: String?): RemoteScheduleConflict? = entries.firstOrNull { it.wire == value }
    }
}

/** Time filter window (`DEVICE-EXCHANGE` 1.15 item `FS`). */
enum class RemoteScheduleTimeFilter(val wire: String) {
    ALL("all"),
    SINCE_LAST_RUN("since-last-run"),
    LAST_HOUR("last-hour"),
    LAST_DAY("last-day"),
    ;

    companion object {
        fun fromWire(value: String?): RemoteScheduleTimeFilter? = entries.firstOrNull { it.wire == value }
    }
}

/** File type selection (`DEVICE-EXCHANGE` 1.15 item `FS`). Empty set represents `all`. */
enum class RemoteScheduleFileType(val wire: String) {
    IMAGES("images"),
    AUDIO("audio"),
    VIDEO("video"),
    DOCUMENTS("documents"),
    ;

    companion object {
        fun fromWire(value: String?): RemoteScheduleFileType? = entries.firstOrNull { it.wire == value }
    }
}

/** Read-only halt state on a schedule (`DEVICE-EXCHANGE` 1.15 item `FS`). */
enum class RemoteScheduleHalt(val wire: String) {
    NONE("none"),
    RESOURCE_REMOVED("resource-removed"),
    STOPPED("stopped"),
    ;

    companion object {
        fun fromWire(value: String?): RemoteScheduleHalt =
            entries.firstOrNull { it.wire == value } ?: NONE
    }
}

/**
 * Shared structured reason token for a halted schedule (`state.haltReason`) or a non-ok history run
 * (`runs[].reason`), per `DEVICE-EXCHANGE` 1.50 item `JJ`. Unknown tokens degrade to `null`.
 */
enum class RemoteScheduleReason(val wire: String) {
    SOURCE_MISSING("source-missing"),
    SOURCE_UNREACHABLE("source-unreachable"),
    SOURCE_DENIED("source-denied"),
    DESTINATION_MISSING("destination-missing"),
    DESTINATION_UNREACHABLE("destination-unreachable"),
    DESTINATION_DENIED("destination-denied"),
    RESOURCE_REMOVED("resource-removed"),
    PIN_REQUIRED("pin-required"),
    PERMISSION_REQUIRED("permission-required"),
    DISK_FULL("disk-full"),
    INVALID_DEFINITION("invalid-definition"),
    ;

    companion object {
        fun fromWire(value: String?): RemoteScheduleReason? =
            entries.firstOrNull { it.wire == value }
    }
}

/** What started a recorded run (`DEVICE-EXCHANGE` 1.15 item `FR`). */
enum class RemoteScheduleTrigger(val wire: String) {
    SCHEDULE("schedule"),
    RUN_NOW("run-now"),
    CATCH_UP("catch-up"),
    ;

    companion object {
        fun fromWire(value: String?): RemoteScheduleTrigger =
            entries.firstOrNull { it.wire == value } ?: SCHEDULE
    }
}

/** Outcome of a recorded run or last state (`DEVICE-EXCHANGE` 1.15 items `FR` and `FS`). */
enum class RemoteScheduleRunOutcome(val wire: String) {
    OK("ok"),
    FAILED("failed"),
    REFUSED("refused"),
    SKIPPED("skipped"),
    CANCELLED("cancelled"),
    NONE("none"),
    ;

    companion object {
        fun fromWire(value: String?): RemoteScheduleRunOutcome =
            entries.firstOrNull { it.wire == value } ?: NONE
    }
}

/** One place offered by the target device (`places` verb, item `FR`). */
data class RemoteSchedulePlace(
    val deviceId: String,
    val resourceId: String,
    val name: String,
    val readOnly: Boolean,
)

/** A schedule source or destination location (`DEVICE-EXCHANGE` 1.15 item `FS`). */
sealed interface RemoteScheduleLocation {
    data class Resource(
        val deviceId: String,
        val resourceId: String,
        val path: String = "",
    ) : RemoteScheduleLocation

    /** Read-only display location for a native disk path returned by `list`; never writable. */
    data class LocalDisplay(val label: String) : RemoteScheduleLocation
}

/** Wall-clock start time on the answering device's own clock (`0..23`, `0..59`). */
data class RemoteScheduleTimeOfDay(val hour: Int, val minute: Int)

/** Optional file matching conditions (`DEVICE-EXCHANGE` 1.15 item `FS`). */
data class RemoteScheduleConditions(
    val nameMask: String? = null,
    val excludeMask: String? = null,
    val minAgeHours: Int? = null,
    val maxAgeHours: Int? = null,
    val minSizeBytes: Long? = null,
    val maxSizeBytes: Long? = null,
    val includeHidden: Boolean? = null,
)

/** Complete remote schedule definition (`DEVICE-EXCHANGE` 1.15 item `FS`). */
data class RemoteScheduleDefinition(
    val name: String? = null,
    val enabled: Boolean = true,
    val action: RemoteScheduleAction,
    val source: RemoteScheduleLocation,
    val destination: RemoteScheduleLocation? = null,
    val fileTypes: Set<RemoteScheduleFileType> = emptySet(),
    val timeFilter: RemoteScheduleTimeFilter = RemoteScheduleTimeFilter.ALL,
    val conditions: RemoteScheduleConditions? = null,
    val at: RemoteScheduleTimeOfDay,
    val intervalMinutes: Int,
    val conflict: RemoteScheduleConflict? = RemoteScheduleConflict.SKIP,
    val deleteOriginalsAfterVerify: Boolean? = null,
    val keepCount: Int? = null,
    val sealed: Boolean = false,
)

/** Read-only runtime state of a remote schedule (`DEVICE-EXCHANGE` 1.15 item `FS`). */
data class RemoteScheduleState(
    val lastRunAt: String? = null,
    val lastSuccessAt: String? = null,
    val nextRunAt: String? = null,
    val lastOutcome: RemoteScheduleRunOutcome = RemoteScheduleRunOutcome.NONE,
    val lastFileCount: Int = 0,
    val lastFailedCount: Int = 0,
    val running: Boolean = false,
    val halt: RemoteScheduleHalt = RemoteScheduleHalt.NONE,
    val haltReason: RemoteScheduleReason? = null,
)

/** One remote schedule returned by `list` or `save`. */
data class RemoteScheduleOperation(
    val operationId: String,
    val definition: RemoteScheduleDefinition,
    val state: RemoteScheduleState,
)

/** One run entry returned by `history`. */
data class RemoteScheduleRun(
    val startedAt: String?,
    val finishedAt: String?,
    val trigger: RemoteScheduleTrigger,
    val outcome: RemoteScheduleRunOutcome,
    val files: Int,
    val failed: Int,
    val reason: RemoteScheduleReason? = null,
)

data class RemoteSchedulePlacesResult(
    val places: List<RemoteSchedulePlace>,
    val truncated: Boolean,
)

data class RemoteScheduleListResult(
    val operations: List<RemoteScheduleOperation>,
    val truncated: Boolean,
)

data class RemoteScheduleSaveResult(
    val operationId: String,
    val operation: RemoteScheduleOperation,
)

data class RemoteScheduleRunResult(val started: Boolean)

data class RemoteScheduleHistoryResult(
    val runs: List<RemoteScheduleRun>,
    val truncated: Boolean,
)

/** Result of one remote-schedule request across wire, E2E, and sealed payload layers. */
sealed interface RemoteScheduleOutcome<out T> {
    data class Ok<T>(val value: T) : RemoteScheduleOutcome<T>
    data class ServerRefused(val reason: String) : RemoteScheduleOutcome<Nothing>
    data class DeviceRefused(val reason: String, val member: String? = null) : RemoteScheduleOutcome<Nothing>
    data object E2eMissing : RemoteScheduleOutcome<Nothing>
    data object KeyChanged : RemoteScheduleOutcome<Nothing>
    data object SealedFailed : RemoteScheduleOutcome<Nothing>
    data object PayloadTooLarge : RemoteScheduleOutcome<Nothing>
    data object TimedOut : RemoteScheduleOutcome<Nothing>
    data object NotSent : RemoteScheduleOutcome<Nothing>
}

/** Maps any non-Ok [RemoteScheduleOutcome] into its item `FU` / `DR` [ExchangeDiagnosis]. */
object RemoteScheduleDiagnosisMapper {

    fun toDiagnosis(outcome: RemoteScheduleOutcome<*>): ExchangeDiagnosis? {
        val message = when (outcome) {
            is RemoteScheduleOutcome.Ok -> return null
            is RemoteScheduleOutcome.ServerRefused ->
                ExchangeMessage.ofSchedule(outcome.reason, clearServerRefusal = true)
            is RemoteScheduleOutcome.DeviceRefused ->
                ExchangeMessage.ofSchedule(outcome.reason, clearServerRefusal = false)
            RemoteScheduleOutcome.E2eMissing -> ExchangeMessage.E2E_MISSING
            RemoteScheduleOutcome.KeyChanged -> ExchangeMessage.KEY_CHANGED
            RemoteScheduleOutcome.SealedFailed -> ExchangeMessage.SEALED_FAILED
            RemoteScheduleOutcome.PayloadTooLarge -> ExchangeMessage.SCHEDULE_INVALID_PAYLOAD
            RemoteScheduleOutcome.TimedOut -> ExchangeMessage.SCHEDULE_TIMEOUT
            RemoteScheduleOutcome.NotSent -> ExchangeMessage.SCHEDULE_UNAVAILABLE
        }
        return ExchangeDiagnosis(message, listOfNotNull(message.step))
    }
}
