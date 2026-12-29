package com.sza.fastmediasorter.ui.scheduledops.helpers

import android.content.Context
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.UnitSystemEntryPoint
import com.sza.fastmediasorter.databinding.ItemRemoteScheduledOperationBinding
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleAction
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleCodec
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleHalt
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleLocation
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleOperation
import com.sza.fastmediasorter.domain.remoteschedule.RemoteSchedulePlace
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleRunOutcome
import com.sza.fastmediasorter.ui.scheduledops.RemoteScheduleReasonText
import dagger.hilt.android.EntryPointAccessors

/** Lists one remote device's scheduled operations, resolving place names and state indicators. */
class RemoteScheduledOperationsAdapter(
    private val onToggle: (RemoteScheduleOperation) -> Unit,
    private val onEdit: (RemoteScheduleOperation) -> Unit,
    private val onDelete: (RemoteScheduleOperation) -> Unit,
    private val onRunNow: (RemoteScheduleOperation) -> Unit,
    private val onHistory: (RemoteScheduleOperation) -> Unit,
) : ListAdapter<RemoteScheduleOperation, RemoteScheduledOperationsAdapter.ViewHolder>(DiffCallback) {

    private var placeNames: Map<Pair<String, String>, String> = emptyMap()

    fun updatePlaces(places: List<RemoteSchedulePlace>) {
        val next = places.associate { (it.deviceId to it.resourceId) to it.name }
        if (next != placeNames) {
            placeNames = next
            notifyItemRangeChanged(0, itemCount)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(ItemRemoteScheduledOperationBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(private val b: ItemRemoteScheduledOperationBinding) :
        RecyclerView.ViewHolder(b.root) {

        fun bind(op: RemoteScheduleOperation) {
            val ctx = b.root.context
            val def = op.definition
            val state = op.state

            b.switchRemoteEnabled.setOnCheckedChangeListener(null)
            b.switchRemoteEnabled.setCheckedSilently(def.enabled)
            b.switchRemoteEnabled.setIcon(iconFor(def.action))
            b.switchRemoteEnabled.setTitle(def.name?.takeIf { it.isNotBlank() } ?: actionLabel(ctx, def.action))
            b.switchRemoteEnabled.setOnCheckedChangeListener { _ -> onToggle(op) }
            b.progressRemoteRunning.isVisible = state.running

            val sourceLabel = formatLocation(ctx, def.source)
            val destLabel = def.destination?.let { formatLocation(ctx, it) }
            b.tvRemoteRoute.text = if (destLabel != null) "$sourceLabel -> $destLabel" else sourceLabel

            b.tvRemoteScheduleInfo.text = buildScheduleInfo(ctx, op)
            bindStatusLine(ctx, op)
            b.tvRemoteLastRun.text = buildLastRunText(ctx, op)

            b.btnRemoteHistory.setOnClickListener { onHistory(op) }
            b.btnRemoteRunNow.isEnabled = !state.running
            b.btnRemoteRunNow.setOnClickListener { onRunNow(op) }
            b.btnRemoteEdit.setOnClickListener { onEdit(op) }
            b.btnRemoteDelete.setOnClickListener { onDelete(op) }
        }

        private fun bindStatusLine(ctx: Context, op: RemoteScheduleOperation) {
            val statusView = b.tvRemoteStatusLine
            val textAndColor = when {
                op.state.running ->
                    ctx.getString(R.string.remote_schedule_status_running) to
                        com.google.android.material.R.attr.colorSecondary
                op.state.halt != RemoteScheduleHalt.NONE && op.state.haltReason != null ->
                    ctx.getString(
                        R.string.remote_schedule_status_halted_with_reason,
                        ctx.getString(RemoteScheduleReasonText.of(op.state.haltReason)),
                    ) to androidx.appcompat.R.attr.colorError
                op.state.halt == RemoteScheduleHalt.RESOURCE_REMOVED ->
                    ctx.getString(R.string.remote_schedule_status_halted_resource) to
                        androidx.appcompat.R.attr.colorError
                op.state.halt == RemoteScheduleHalt.STOPPED ->
                    ctx.getString(R.string.remote_schedule_status_halted_stopped) to
                        androidx.appcompat.R.attr.colorError
                op.definition.sealed ->
                    ctx.getString(R.string.remote_schedule_sealed_badge) to
                        com.google.android.material.R.attr.colorSecondary
                else -> null
            }
            statusView.isVisible = textAndColor != null
            if (textAndColor != null) {
                statusView.text = textAndColor.first
                val color = MaterialColors.getColor(statusView, textAndColor.second)
                statusView.setTextColor(ColorStateList.valueOf(color))
            }
        }

        private fun buildScheduleInfo(ctx: Context, op: RemoteScheduleOperation): String {
            val hh = op.definition.at.hour.toString().padStart(2, '0')
            val mm = op.definition.at.minute.toString().padStart(2, '0')
            val interval = formatInterval(ctx, op.definition.intervalMinutes)
            val base = ctx.getString(R.string.scheduled_op_schedule_summary, "$hh:$mm", interval)
            val nextRun = op.state.nextRunAt?.let { raw -> formatIsoTime(ctx, raw) }
            return if (nextRun != null) {
                "$base · ${ctx.getString(R.string.remote_schedule_next_run, nextRun)}"
            } else {
                base
            }
        }

        private fun buildLastRunText(ctx: Context, op: RemoteScheduleOperation): String {
            val state = op.state
            val at = state.lastRunAt?.let { formatIsoTime(ctx, it) }
            return if (at == null || state.lastOutcome == RemoteScheduleRunOutcome.NONE) {
                ctx.getString(R.string.scheduled_op_last_success_never)
            } else {
                val outcomeLabel = outcomeLabel(ctx, state.lastOutcome)
                ctx.getString(R.string.remote_schedule_last_run_summary, at, outcomeLabel)
            }
        }

        private fun formatLocation(ctx: Context, location: RemoteScheduleLocation): String = when (location) {
            is RemoteScheduleLocation.LocalDisplay ->
                ctx.getString(R.string.remote_schedule_local_folder_tag, location.label)
            is RemoteScheduleLocation.Resource -> {
                val base = placeNames[location.deviceId to location.resourceId] ?: location.resourceId
                if (location.path.isNotBlank()) "$base/${location.path}" else base
            }
        }
    }

    private fun iconFor(action: RemoteScheduleAction): Int = when (action) {
        RemoteScheduleAction.COPY -> R.drawable.ic_copy
        RemoteScheduleAction.MOVE -> R.drawable.ic_move
        RemoteScheduleAction.DELETE -> R.drawable.ic_delete
        RemoteScheduleAction.ARCHIVE -> R.drawable.ic_archive
        RemoteScheduleAction.BACKUP -> R.drawable.ic_archive
    }

    private fun actionLabel(ctx: Context, action: RemoteScheduleAction): String = when (action) {
        RemoteScheduleAction.COPY -> ctx.getString(R.string.scheduled_ops_op_copy)
        RemoteScheduleAction.MOVE -> ctx.getString(R.string.scheduled_ops_op_move)
        RemoteScheduleAction.DELETE -> ctx.getString(R.string.scheduled_ops_op_delete)
        RemoteScheduleAction.ARCHIVE -> ctx.getString(R.string.scheduled_ops_op_archive)
        RemoteScheduleAction.BACKUP -> ctx.getString(R.string.remote_schedule_action_backup)
    }

    private fun outcomeLabel(ctx: Context, outcome: RemoteScheduleRunOutcome): String = when (outcome) {
        RemoteScheduleRunOutcome.OK -> ctx.getString(R.string.remote_schedule_outcome_ok)
        RemoteScheduleRunOutcome.FAILED -> ctx.getString(R.string.remote_schedule_outcome_failed)
        RemoteScheduleRunOutcome.REFUSED -> ctx.getString(R.string.remote_schedule_outcome_refused)
        RemoteScheduleRunOutcome.SKIPPED -> ctx.getString(R.string.remote_schedule_outcome_skipped)
        RemoteScheduleRunOutcome.CANCELLED -> ctx.getString(R.string.remote_schedule_outcome_cancelled)
        RemoteScheduleRunOutcome.NONE -> ctx.getString(R.string.remote_schedule_outcome_none)
    }

    private fun formatInterval(ctx: Context, totalMinutes: Int): String {
        val hours = totalMinutes / MINUTES_PER_HOUR
        val mins = totalMinutes % MINUTES_PER_HOUR
        return when {
            hours > 0 && mins > 0 -> ctx.getString(R.string.scheduled_op_interval_hm, hours, mins)
            hours > 0 -> ctx.getString(R.string.scheduled_op_interval_h, hours)
            else -> ctx.getString(R.string.scheduled_op_interval_m, mins)
        }
    }

    private fun formatIsoTime(ctx: Context, raw: String): String {
        val epochMs = RemoteScheduleCodec.parseIsoEpochMillis(raw) ?: return raw
        val seam = EntryPointAccessors.fromApplication(ctx.applicationContext, UnitSystemEntryPoint::class.java)
        return seam.quantityFormatter().format(Quantity.DateTime(epochMs), seam.unitSystemProvider().value)
    }

    private object DiffCallback : DiffUtil.ItemCallback<RemoteScheduleOperation>() {
        override fun areItemsTheSame(oldItem: RemoteScheduleOperation, newItem: RemoteScheduleOperation): Boolean =
            oldItem.operationId == newItem.operationId

        override fun areContentsTheSame(oldItem: RemoteScheduleOperation, newItem: RemoteScheduleOperation): Boolean =
            oldItem == newItem
    }

    private companion object {
        const val MINUTES_PER_HOUR = 60
    }
}
