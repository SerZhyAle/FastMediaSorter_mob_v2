package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.text.BidiFormatter
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.externalControlLabel
import com.sza.fastmediasorter.databinding.ExternalControlContentBinding
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionOutcome
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRecord
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.ui.browse.AdapterFileInfoFormatter
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText

/** Renders T4 (accepted commands) and T5 (request log, answered questions) for [ExternalControlScreenManager]. */
internal class ExternalControlTargetInfoSection(
    private val context: Context,
    private val sections: ExternalControlContentBinding,
) {
    fun renderCommands(commands: List<RemoteVerbSpec>) {
        val target = sections.externalControlCommandRows
        target.removeAllViews()
        sections.headerExternalControlCommands.setSummary(
            context.resources.getQuantityString(
                R.plurals.external_control_summary_commands,
                commands.size,
                commands.size,
            ),
        )
        val marginSmall = context.resources.getDimensionPixelSize(R.dimen.margin_small)
        val cardPad = context.resources.getDimensionPixelSize(R.dimen.margin_medium)
        val strokePx = (CARD_STROKE_DP * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)

        ExternalControlUiPolicy.groupAcceptedCommands(commands).forEach { (riskClass, verbs) ->
            val card = MaterialCardView(context).apply {
                radius = context.resources.getDimension(R.dimen.card_corner_radius)
                cardElevation = 0f
                strokeWidth = strokePx
                strokeColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
                setContentPadding(cardPad, cardPad, cardPad, cardPad)
            }
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            list.addView(
                TextView(context).apply {
                    // The heading is the class-* word alone, so that a UI dump reads the contract's text.
                    setText(riskClass.externalControlLabel())
                    setContractElementId(ExternalControlElementIds.acceptedClass(riskClass))
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
                    setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
                },
            )
            verbs.forEach { spec ->
                list.addView(
                    TextView(context).apply {
                        text = RemoteCommandLogText.summary(context, spec.name, spec.summary)
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                        setPadding(0, marginSmall, 0, 0)
                    },
                )
                if (spec.confirm == RemoteConfirm.DEVICE) {
                    list.addView(
                        TextView(context).apply {
                            text = context.getString(R.string.external_control_asks_here)
                            setContractElementId(ExternalControlElementIds.ASKS_HERE)
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                            setTextColor(
                                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant),
                            )
                        },
                    )
                }
            }
            card.addView(list)
            target.addView(
                card,
                LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = marginSmall * DOUBLE_MARGIN },
            )
        }
    }

    fun renderLog(
        entries: List<RemoteCommandLogEntry>,
        deviceNames: Map<String, String>,
        fullLog: Boolean,
    ) {
        val container = sections.externalControlLogRows
        container.removeAllViews()
        val visible = if (fullLog) entries else entries.takeLast(RECENT_LIMIT)
        if (visible.isEmpty()) {
            container.addLogLine(
                label = context.getString(R.string.external_control_t5_empty),
                status = null,
                divider = false,
                elementId = ExternalControlElementIds.T5_EMPTY,
            )
        } else {
            val reversed = visible.asReversed()
            reversed.forEachIndexed { index, entry ->
                container.addLogLine(
                    label = RemoteCommandLogText.line(context, entry, deviceNames),
                    status = entry.status,
                    divider = index > 0,
                )
            }
        }
        updateLogHeaderSummary(entries, deviceNames)
    }

    fun updateLogHeaderSummary(
        entries: List<RemoteCommandLogEntry>,
        deviceNames: Map<String, String>,
    ) {
        val header = sections.headerExternalControlLog
        if (header.isExpanded()) {
            val countText = if (entries.isEmpty()) {
                null
            } else {
                context.getString(R.string.external_control_summary_count, entries.size)
            }
            header.setSummary(countText)
            return
        }
        val latest = entries.lastOrNull()
        val summary = if (latest == null) {
            context.getString(R.string.external_control_t5_empty)
        } else {
            context.getString(
                R.string.external_control_summary_count_preview,
                entries.size,
                RemoteCommandLogText.line(context, latest, deviceNames),
            )
        }
        header.setSummary(summary)
    }

    /** The local `t5-asks` sub-list of WINDOW section 4 T5, laid out like the request log lines. */
    fun renderAsks(records: List<DeviceQuestionRecord>) {
        val container = sections.externalControlAskRows
        container.removeAllViews()
        if (records.isEmpty()) {
            container.addLogLine(
                label = context.getString(R.string.external_control_t5_asks_empty),
                status = null,
                divider = false,
                elementId = ExternalControlElementIds.T5_ASKS_EMPTY,
            )
            return
        }
        records.sortedByDescending(DeviceQuestionRecord::timeMillis).forEachIndexed { index, record ->
            container.addLogLine(label = askLine(record), status = null, divider = index > 0)
        }
    }

    private fun askLine(record: DeviceQuestionRecord): String {
        val bidi = BidiFormatter.getInstance()
        val sender = record.senderProduct?.let { "${record.senderName} ($it)" } ?: record.senderName
        val result = when (record.outcome) {
            DeviceQuestionOutcome.ANSWERED ->
                record.answer?.let { bidi.unicodeWrap(it) } ?: context.getString(R.string.external_control_outcome_done)
            DeviceQuestionOutcome.NO_REPLY -> context.getString(R.string.external_control_outcome_no_reply)
            DeviceQuestionOutcome.WITHDRAWN -> context.getString(R.string.external_control_outcome_ask_withdrawn)
            DeviceQuestionOutcome.NOT_PERMITTED -> context.getString(R.string.external_control_outcome_not_permitted)
        }
        return context.getString(
            R.string.external_control_log_line,
            AdapterFileInfoFormatter.formatTimestamp(context, record.timeMillis),
            bidi.unicodeWrap(sender),
            bidi.unicodeWrap(record.question),
            result,
        )
    }

    private fun LinearLayout.addLogLine(
        label: String,
        status: String?,
        divider: Boolean,
        elementId: String? = null,
    ) {
        val padV = context.resources.getDimensionPixelSize(R.dimen.margin_small)
        if (divider) {
            addView(
                View(context).apply {
                    setBackgroundColor(
                        MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant),
                    )
                },
                LinearLayout.LayoutParams(MATCH, 1),
            )
        }
        addView(
            TextView(context).apply {
                text = label
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setPadding(0, padV, 0, padV)
                setContractElementId(elementId)
                when (status) {
                    RemoteCommandAnswer.STATUS_DONE, RemoteCommandAnswer.STATUS_ACCEPTED -> Unit
                    RemoteCommandAnswer.STATUS_FAILED,
                    RemoteCommandAnswer.STATUS_REFUSED,
                    RemoteCommandLogEntry.STATUS_SEALED_FAILED,
                    -> setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
                }
            },
        )
    }

    private companion object {
        const val RECENT_LIMIT = 20
        const val CARD_STROKE_DP = 1
        const val DOUBLE_MARGIN = 2
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
