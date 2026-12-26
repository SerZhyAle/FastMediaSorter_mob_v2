package com.sza.fastmediasorter.ui.streams.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.format.QuantityFormatter
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.domain.streams.StreamMarksAccountReport
import com.sza.fastmediasorter.domain.streams.StreamMarksAccountSyncState
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.unit.UnitSystemProvider
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/** Turns the per-account answers of one "Sync now" into dialog text (STREAM-MARKS-SYNC rules 26 and 27). */
class StreamMarksReportTextFormatter(private val context: Context) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface FormatEntryPoint {
        fun quantityFormatter(): QuantityFormatter
        fun unitSystemProvider(): UnitSystemProvider
    }

    // Reached through an entry point: StreamsActivity is at the file size limit, so nothing is threaded through it.
    private val format by lazy {
        EntryPointAccessors.fromApplication(context.applicationContext, FormatEntryPoint::class.java)
    }

    fun format(reports: List<StreamMarksAccountReport>): String =
        reports.joinToString(separator = "\n\n") { formatAccount(it) }

    private fun formatAccount(report: StreamMarksAccountReport): String {
        val name = if (report.isDrive) {
            context.getString(R.string.stream_marks_account_drive, report.displayName)
        } else {
            report.displayName
        }
        return when (val state = report.state) {
            is StreamMarksAccountSyncState.Synced -> formatSynced(name, state)
            is StreamMarksAccountSyncState.Failed ->
                context.getString(R.string.stream_marks_failed, name, reasonOf(state.failure))
            else -> context.getString(R.string.stream_marks_still_running, name)
        }
    }

    private fun formatSynced(name: String, state: StreamMarksAccountSyncState.Synced): String {
        val outcome = state.outcome
        val summary = context.getString(
            R.string.stream_marks_account_summary,
            name,
            timeOf(state),
            outcome.pinsAdded,
            outcome.pinsRemoved,
            outcome.favoritesAdded,
            outcome.favoritesRemoved,
        )
        return (listOf(summary) + detailLines(state)).joinToString(separator = "\n")
    }

    /** The same answer for a settings row, whose title already names the account. */
    fun formatRowSummary(state: StreamMarksAccountSyncState.Synced): String {
        val outcome = state.outcome
        val summary = context.getString(
            R.string.stream_marks_row_summary,
            timeOf(state),
            outcome.pinsAdded,
            outcome.pinsRemoved,
            outcome.favoritesAdded,
            outcome.favoritesRemoved,
        )
        return (listOf(summary) + detailLines(state)).joinToString(separator = "\n")
    }

    private fun timeOf(state: StreamMarksAccountSyncState.Synced): String = format.quantityFormatter()
        .format(Quantity.DateTime(state.syncedAtMs), format.unitSystemProvider().value)

    private fun detailLines(state: StreamMarksAccountSyncState.Synced): List<String> {
        val outcome = state.outcome
        val lines = mutableListOf<String>()
        if (outcome.channelsAdded > 0) {
            lines += context.getString(R.string.stream_marks_channels_added, outcome.channelsAdded)
        }
        if (outcome.staying > 0) lines += context.getString(R.string.stream_marks_staying, outcome.staying)
        if (outcome.hasNewer) lines += context.getString(R.string.stream_marks_newer_skipped)
        if (outcome.awaitsOthers) lines += context.getString(R.string.stream_marks_awaits_others)
        outcome.refusal?.let { lines += context.getString(R.string.stream_marks_not_published, reasonOf(it)) }
        return lines
    }

    fun reasonOf(failure: MarksFailure): String = context.getString(
        when (failure) {
            MarksFailure.SIGN_IN_REQUIRED -> R.string.stream_marks_reason_sign_in
            MarksFailure.CONSENT_REQUIRED -> R.string.stream_marks_reason_consent
            MarksFailure.OFFLINE -> R.string.stream_marks_reason_offline
            MarksFailure.BUSY -> R.string.stream_marks_reason_busy
            MarksFailure.STORAGE_FULL -> R.string.stream_marks_reason_storage_full
            MarksFailure.NOT_PERMITTED -> R.string.stream_marks_reason_not_permitted
            MarksFailure.NOT_SUPPORTED -> R.string.stream_marks_reason_not_supported
            MarksFailure.TOO_LONG -> R.string.stream_marks_reason_too_long
            MarksFailure.OTHER -> R.string.stream_marks_reason_other
        },
    )
}
