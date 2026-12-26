package com.sza.fastmediasorter.wear.ui.exchange

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.domain.model.WearMarksReport
import com.sza.fastmediasorter.wear.ui.common.LocalWearDateTimeFormatter
import com.sza.fastmediasorter.wear.ui.common.LocalWearUnitSystem
import com.sza.fastmediasorter.wear.ui.common.StandardWearAlertDialog
import com.sza.fastmediasorter.wear.ui.common.StandardWearToggleChip

private val RESULT_HORIZONTAL_PADDING = 16.dp
private val RESULT_VERTICAL_PADDING = 2.dp
private const val UNUSABLE_ALPHA = 0.5f

/**
 * STREAM-MARKS-SYNC on one server entry: the switch, and under it the result of the last sync (rule 27) or why
 * the switch cannot be used (rule 30). A switch that is on stays usable so it can always be turned off.
 */
@Composable
internal fun MarksBlock(row: WearExchangeServerRow, onSwitch: (Boolean) -> Unit) {
    val entry = row.entry
    val isUsable = entry.marksOffered || entry.marksSync
    StandardWearToggleChip(
        label = stringResource(R.string.wear_marks_switch),
        checked = entry.marksSync,
        onCheckedChange = { isOn -> if (isUsable) onSwitch(isOn) },
        modifier = if (isUsable) {
            Modifier.fillMaxWidth()
        } else {
            Modifier.fillMaxWidth().alpha(UNUSABLE_ALPHA).semantics { disabled() }
        },
    )
    val text = when {
        !isUsable -> stringResource(reasonOf(unofferedReason(entry)))
        entry.marksSync -> resultText(row.marksReport, row.marksFailure)
        else -> null
    }
    if (text != null) {
        Text(
            text = text,
            style = MaterialTheme.typography.caption2,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = RESULT_HORIZONTAL_PADDING, vertical = RESULT_VERTICAL_PADDING),
        )
    }
}

/** The question before switching on, the offer to delete after switching off, and a delete that failed. */
@Composable
internal fun MarksDialog(
    overlay: WearExchangeServersOverlay,
    onTurnOn: (WearExchangeEntry) -> Unit,
    onDelete: (WearExchangeEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    when (overlay) {
        is WearExchangeServersOverlay.AskMarks -> StandardWearAlertDialog(
            show = true,
            title = stringResource(R.string.wear_marks_switch),
            message = listOf(
                addressOf(overlay.entry),
                stringResource(R.string.wear_marks_ask_server),
                stringResource(R.string.wear_marks_ask_both),
            ).joinToString("\n\n"),
            onConfirm = { onTurnOn(overlay.entry) },
            onDismissRequest = onDismiss,
            confirmLabel = stringResource(R.string.wear_marks_turn_on),
            cancelLabel = stringResource(R.string.cancel),
        )
        is WearExchangeServersOverlay.AskMarksDelete -> StandardWearAlertDialog(
            show = true,
            title = stringResource(R.string.wear_marks_delete_question),
            message = addressOf(overlay.entry),
            onConfirm = { onDelete(overlay.entry) },
            onDismissRequest = onDismiss,
            confirmLabel = stringResource(R.string.wear_marks_delete),
            cancelLabel = stringResource(R.string.wear_marks_keep),
            isDestructive = true,
        )
        is WearExchangeServersOverlay.MarksDeleteFailed -> StandardWearAlertDialog(
            show = true,
            title = stringResource(reasonOf(overlay.failure)),
            onConfirm = onDismiss,
            onDismissRequest = onDismiss,
            confirmLabel = stringResource(R.string.ok),
            cancelLabel = null,
        )
        else -> Unit
    }
}

// An entry this build has not opened yet has no features to judge by.
private fun unofferedReason(entry: WearExchangeEntry): MarksFailure = when {
    entry.accountKind == WearExchangeEntry.ACCOUNT_KIND_GUEST -> MarksFailure.NOT_PERMITTED
    entry.features == null -> MarksFailure.OFFLINE
    else -> MarksFailure.NOT_SUPPORTED
}

@Composable
private fun resultText(report: WearMarksReport?, failure: MarksFailure?): String? {
    val lines = mutableListOf<String>()
    if (report != null) {
        val result = report.result
        val time = LocalWearDateTimeFormatter.current.formatDateTime(report.atMillis, LocalWearUnitSystem.current)
        lines += stringResource(
            R.string.wear_marks_summary,
            time,
            result.pinsAdded,
            result.pinsRemoved,
            result.favoritesAdded,
            result.favoritesRemoved,
        )
        if (result.channelsAdded > 0) {
            lines += stringResource(R.string.wear_marks_channels_added, result.channelsAdded)
        }
        if (result.staying > 0) lines += stringResource(R.string.wear_marks_staying, result.staying)
        if (result.hasNewer) lines += stringResource(R.string.wear_marks_newer_skipped)
        if (result.awaitsOthers) lines += stringResource(R.string.wear_marks_awaits_others)
        val refusal = result.refusal
        if (refusal != null) {
            lines += stringResource(R.string.wear_marks_not_published, stringResource(reasonOf(refusal)))
        }
    }
    if (failure != null) lines += stringResource(reasonOf(failure))
    return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
}

@StringRes
private fun reasonOf(failure: MarksFailure): Int = when (failure) {
    MarksFailure.SIGN_IN_REQUIRED, MarksFailure.CONSENT_REQUIRED -> R.string.wear_marks_reason_sign_in
    MarksFailure.OFFLINE -> R.string.wear_marks_reason_offline
    MarksFailure.BUSY -> R.string.wear_marks_reason_busy
    MarksFailure.STORAGE_FULL -> R.string.wear_marks_reason_storage_full
    MarksFailure.NOT_PERMITTED -> R.string.wear_marks_reason_not_permitted
    MarksFailure.NOT_SUPPORTED -> R.string.wear_marks_reason_not_supported
    MarksFailure.TOO_LONG -> R.string.wear_marks_reason_too_long
    MarksFailure.OTHER -> R.string.wear_marks_reason_other
}
