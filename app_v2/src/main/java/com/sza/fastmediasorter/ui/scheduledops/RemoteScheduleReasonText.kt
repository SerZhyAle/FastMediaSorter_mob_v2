package com.sza.fastmediasorter.ui.scheduledops

import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleReason

/** Plain-language UI string for each `DEVICE-EXCHANGE` 1.50 item `JJ` remote schedule reason token. */
object RemoteScheduleReasonText {

    @StringRes
    fun of(reason: RemoteScheduleReason): Int = when (reason) {
        RemoteScheduleReason.SOURCE_MISSING -> R.string.remote_schedule_reason_source_missing
        RemoteScheduleReason.SOURCE_UNREACHABLE -> R.string.remote_schedule_reason_source_unreachable
        RemoteScheduleReason.SOURCE_DENIED -> R.string.remote_schedule_reason_source_denied
        RemoteScheduleReason.DESTINATION_MISSING -> R.string.remote_schedule_reason_destination_missing
        RemoteScheduleReason.DESTINATION_UNREACHABLE -> R.string.remote_schedule_reason_destination_unreachable
        RemoteScheduleReason.DESTINATION_DENIED -> R.string.remote_schedule_reason_destination_denied
        RemoteScheduleReason.RESOURCE_REMOVED -> R.string.remote_schedule_reason_resource_removed
        RemoteScheduleReason.PIN_REQUIRED -> R.string.remote_schedule_reason_pin_required
        RemoteScheduleReason.PERMISSION_REQUIRED -> R.string.remote_schedule_reason_permission_required
        RemoteScheduleReason.DISK_FULL -> R.string.remote_schedule_reason_disk_full
        RemoteScheduleReason.INVALID_DEFINITION -> R.string.remote_schedule_reason_invalid_definition
    }
}
