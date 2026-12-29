package com.sza.fastmediasorter.ui.scheduledops.helpers

import android.content.Context
import android.view.LayoutInflater
import androidx.activity.ComponentActivity
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.UnitSystemEntryPoint
import com.sza.fastmediasorter.databinding.DialogScheduledRunHistoryBinding
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleCodec
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleHistoryResult
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleRun
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleRunOutcome
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleTrigger
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.scheduledops.RemoteScheduleReasonText
import com.sza.fastmediasorter.ui.scheduledops.ScheduledRunHistoryAdapter
import com.sza.fastmediasorter.ui.scheduledops.ScheduledRunHistoryRow
import com.sza.fastmediasorter.util.showBoundTo
import dagger.hilt.android.EntryPointAccessors

/** Shows up to 50 run records from a remote `history` response using [DialogScheduledRunHistoryBinding]. */
class RemoteScheduledRunHistoryDialogManager(private val host: ComponentActivity) {

    fun show(scheduleLabel: String, result: RemoteScheduleHistoryResult) {
        val body = DialogScheduledRunHistoryBinding.inflate(LayoutInflater.from(host))
        body.tvScheduleLabel.text = scheduleLabel
        body.tvRunHistoryTruncated.isVisible = result.truncated
        body.tvRunHistoryEmpty.isVisible = result.runs.isEmpty()
        body.rvRunHistory.isVisible = result.runs.isNotEmpty()
        body.rvRunHistory.layoutManager = LinearLayoutManager(host)
        body.rvRunHistory.adapter = ScheduledRunHistoryAdapter(onDetails = {}).also { adapter ->
            adapter.submitList(result.runs.mapIndexed(::toRow))
        }
        MaterialAlertDialogBuilder(host)
            .setTitle(R.string.scheduled_ops_history_title)
            .setView(body.root)
            .setPositiveButton(R.string.close, null)
            .showBoundTo(host)
            ?.let { DialogHelpEntryManager.attach(it, "dialog_scheduled_run_history") }
    }

    private fun toRow(index: Int, run: RemoteScheduleRun): ScheduledRunHistoryRow {
        val parsedMs = RemoteScheduleCodec.parseIsoEpochMillis(run.startedAt)
        val whenText = parsedMs?.let { formatTime(host, it) } ?: run.startedAt.orEmpty()
        val trigger = triggerLabel(run.trigger)
        val outcome = outcomeLabel(run.outcome)
        val headline = if (run.reason != null) {
            host.getString(
                R.string.remote_schedule_history_row_with_reason,
                whenText,
                trigger,
                outcome,
                host.getString(RemoteScheduleReasonText.of(run.reason)),
                run.files,
                run.failed,
            )
        } else {
            host.getString(
                R.string.remote_schedule_history_row,
                whenText,
                trigger,
                outcome,
                run.files,
                run.failed,
            )
        }
        return ScheduledRunHistoryRow(
            startedAt = parsedMs ?: (System.currentTimeMillis() - index),
            headline = headline,
            details = null,
        )
    }

    private fun triggerLabel(trigger: RemoteScheduleTrigger): String = when (trigger) {
        RemoteScheduleTrigger.SCHEDULE -> host.getString(R.string.remote_schedule_trigger_schedule)
        RemoteScheduleTrigger.RUN_NOW -> host.getString(R.string.remote_schedule_trigger_run_now)
        RemoteScheduleTrigger.CATCH_UP -> host.getString(R.string.remote_schedule_trigger_catch_up)
    }

    private fun outcomeLabel(outcome: RemoteScheduleRunOutcome): String = when (outcome) {
        RemoteScheduleRunOutcome.OK -> host.getString(R.string.remote_schedule_outcome_ok)
        RemoteScheduleRunOutcome.FAILED -> host.getString(R.string.remote_schedule_outcome_failed)
        RemoteScheduleRunOutcome.REFUSED -> host.getString(R.string.remote_schedule_outcome_refused)
        RemoteScheduleRunOutcome.SKIPPED -> host.getString(R.string.remote_schedule_outcome_skipped)
        RemoteScheduleRunOutcome.CANCELLED -> host.getString(R.string.remote_schedule_outcome_cancelled)
        RemoteScheduleRunOutcome.NONE -> host.getString(R.string.remote_schedule_outcome_none)
    }

    private fun formatTime(context: Context, at: Long): String {
        val seam = EntryPointAccessors.fromApplication(context.applicationContext, UnitSystemEntryPoint::class.java)
        return seam.quantityFormatter().format(Quantity.DateTime(at), seam.unitSystemProvider().value)
    }
}
