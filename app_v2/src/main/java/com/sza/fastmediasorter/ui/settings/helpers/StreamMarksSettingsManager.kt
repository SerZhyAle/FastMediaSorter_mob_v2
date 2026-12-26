package com.sza.fastmediasorter.ui.settings.helpers

import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.FragmentSettingsStreamsBinding
import com.sza.fastmediasorter.domain.streams.StreamMarksAccountSyncState
import com.sza.fastmediasorter.domain.streams.StreamMarksRow
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.ui.common.dialog.AppDialog
import com.sza.fastmediasorter.ui.common.widget.SettingsToggleRow
import com.sza.fastmediasorter.ui.settings.StreamsSettingsViewModel
import com.sza.fastmediasorter.ui.streams.helpers.StreamMarksReportTextFormatter
import com.sza.fastmediasorter.utils.collectOnLifecycle

/** Owns the account rows and the dialogs of the channel marks sync group in Settings > Streams. */
class StreamMarksSettingsManager(
    private val fragment: Fragment,
    private val binding: FragmentSettingsStreamsBinding,
    private val viewModel: StreamsSettingsViewModel,
) {

    private val context = fragment.requireContext()
    private val text = StreamMarksReportTextFormatter(context)
    private val rowViews = LinkedHashMap<String, SettingsToggleRow>()
    private var rows: List<StreamMarksRow> = emptyList()

    fun bind() {
        binding.btnStreamMarksSyncNow.setOnClickListener {
            viewModel.syncMarksNow(rows, fragment.requireActivity())
        }
        fragment.collectOnLifecycle(viewModel.marksRows, block = ::render)
    }

    private fun render(newRows: List<StreamMarksRow>) {
        rows = newRows
        // Rows are rebuilt only when the accounts change, so a state update keeps the D-pad focus.
        if (newRows.map { it.key } != rowViews.keys.toList()) rebuild(newRows)
        newRows.forEach(::show)
        binding.groupStreamMarks.isVisible = newRows.isNotEmpty()
        binding.btnStreamMarksSyncNow.isEnabled = newRows.any { it.isEnabled }
    }

    private fun rebuild(newRows: List<StreamMarksRow>) {
        binding.containerStreamMarksAccounts.removeAllViews()
        rowViews.clear()
        newRows.forEach { row ->
            val view = SettingsToggleRow(context)
            view.setIcon(if (row.isDrive) R.drawable.ic_stream else R.drawable.ic_exchange_mono)
            binding.containerStreamMarksAccounts.addView(
                view,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            rowViews[row.key] = view
        }
    }

    private fun show(row: StreamMarksRow) {
        val view = rowViews[row.key] ?: return
        view.setTitle(
            if (row.isDrive) {
                context.getString(R.string.stream_marks_account_drive, row.displayName)
            } else {
                row.displayName
            },
        )
        view.setSubtitle(subtitleOf(row))
        view.setCheckedSilently(row.isEnabled)
        view.isEnabled = row.canTakePart
        view.setOnCheckedChangeListener { checked -> onToggled(view, row, checked) }
    }

    private fun subtitleOf(row: StreamMarksRow): String? {
        if (!row.canTakePart) {
            val failure = if (row.isGuest) MarksFailure.NOT_PERMITTED else MarksFailure.NOT_SUPPORTED
            return text.reasonOf(failure)
        }
        return when (val state = row.state) {
            StreamMarksAccountSyncState.Off -> null
            StreamMarksAccountSyncState.Idle -> context.getString(R.string.stream_marks_row_never)
            StreamMarksAccountSyncState.Syncing -> context.getString(R.string.stream_marks_row_syncing)
            is StreamMarksAccountSyncState.Synced -> text.formatRowSummary(state)
            is StreamMarksAccountSyncState.Failed -> failureText(row, state.failure)
        }
    }

    // A server entry enrolled before the marks sync lacks its role until the same login is connected again.
    private fun failureText(row: StreamMarksRow, failure: MarksFailure): String {
        val isOldEnrollment = failure == MarksFailure.NOT_PERMITTED && !row.isDrive
        return if (isOldEnrollment) context.getString(R.string.stream_marks_reconnect) else text.reasonOf(failure)
    }

    private fun onToggled(view: SettingsToggleRow, row: StreamMarksRow, checked: Boolean) {
        if (checked) {
            // The switch stays off until the person agrees (rule 24).
            view.setCheckedSilently(false)
            askConsent(row)
        } else {
            viewModel.turnMarksOff(row.key)
            offerDeletion(row.key)
        }
    }

    private fun askConsent(row: StreamMarksRow) {
        val carrierRes = if (row.isDrive) {
            R.string.stream_marks_consent_drive
        } else {
            R.string.stream_marks_consent_server
        }
        AppDialog.confirm(
            owner = fragment.viewLifecycleOwner,
            context = context,
            title = context.getString(R.string.stream_marks_consent_title),
            message = context.getString(carrierRes) + "\n\n" + context.getString(R.string.stream_marks_consent_common),
            confirmLabel = context.getString(R.string.stream_marks_consent_confirm),
            onConfirm = { viewModel.turnMarksOn(row, fragment.requireActivity()) },
        )
    }

    private fun offerDeletion(accountKey: String) {
        val appContext = context.applicationContext
        AppDialog.destructive(
            owner = fragment.viewLifecycleOwner,
            context = context,
            title = context.getString(R.string.stream_marks_delete_title),
            message = context.getString(R.string.stream_marks_delete_message),
            confirmLabel = context.getString(R.string.stream_marks_delete_confirm),
            onConfirm = {
                viewModel.deleteMarksList(accountKey) { failure ->
                    Toast.makeText(
                        appContext,
                        appContext.getString(R.string.stream_marks_delete_failed, text.reasonOf(failure)),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            },
        )
    }
}
