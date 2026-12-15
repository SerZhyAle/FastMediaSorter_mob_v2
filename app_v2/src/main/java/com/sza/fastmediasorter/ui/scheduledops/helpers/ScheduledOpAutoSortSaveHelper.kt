package com.sza.fastmediasorter.ui.scheduledops.helpers

import com.sza.fastmediasorter.domain.model.FileTypeFlags
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.ScheduledOperationDraft
import com.sza.fastmediasorter.domain.model.TimeFilter

/** Parameters extracted from [ScheduledOperationDialog] when saving an [ScheduledOpType.AUTO_SORT_RULES] entry. */
internal data class AutoSortScheduleInput(
    val existing: ScheduledOperation?,
    val sourceId: Long,
    val stagedSource: String?,
    val stagedSourceName: String?,
    val stagedSourceReadOnly: Boolean,
    val startHour: Int,
    val startMinute: Int,
    val intervalHours: Int,
    val intervalMinutes: Int,
    val silentMode: Boolean,
)

/** Builds [ScheduledOperationDraft] instances for [ScheduledOpType.AUTO_SORT_RULES] without bloating the dialog. */
internal object ScheduledOpAutoSortSaveHelper {

    fun buildDraft(input: AutoSortScheduleInput): ScheduledOperationDraft {
        val op = ScheduledOperation(
            id = input.existing?.id ?: 0L,
            isEnabled = input.existing?.isEnabled ?: true,
            sourceResourceId = input.sourceId,
            operationType = ScheduledOpType.AUTO_SORT_RULES,
            targetResourceId = null,
            fileTypeMask = FileTypeFlags.DEFAULT,
            timeFilter = TimeFilter.ALL,
            startTimeHour = input.startHour,
            startTimeMinute = input.startMinute,
            intervalHours = input.intervalHours,
            intervalMinutes = input.intervalMinutes,
            silentMode = input.silentMode,
            lastRunAt = input.existing?.lastRunAt,
            lastRunStatus = input.existing?.lastRunStatus,
            workerId = input.existing?.workerId,
            lastSuccessAt = input.existing?.lastSuccessAt,
        )
        return ScheduledOperationDraft(
            operation = op,
            sourceFolderPath = input.stagedSource,
            sourceFolderName = input.stagedSourceName,
            sourceFolderReadOnly = input.stagedSourceReadOnly,
        )
    }
}
