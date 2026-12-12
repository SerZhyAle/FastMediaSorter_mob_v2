package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.ui.common.widget.FocusMaterialCardView
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity

/**
 * Interactive device tile for C1 ("Devices you can control").
 * Packs cleanly into multi-column grids while preserving the full WINDOW.md C1 accessible label,
 * online/transport indicators, selected highlight, and last status or trust warning.
 */
internal class RemoteTargetTileView(private val activity: ExternalControlActivity) {
    val root = FocusMaterialCardView(activity).apply {
        radius = activity.resources.getDimension(R.dimen.card_corner_radius)
        cardElevation = activity.resources.getDimension(R.dimen.card_elevation_low)
        isClickable = true
        isFocusable = true
        val pad = activity.resources.getDimensionPixelSize(R.dimen.margin_medium)
        setContentPadding(pad, pad, pad, pad)
    }

    private val statusDot = ImageView(activity).apply {
        setImageResource(R.drawable.ic_external_control_status_dot)
        importantForAccessibility = ImageView.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val title = TextView(activity).apply {
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
        maxLines = MAX_TITLE_LINES
        ellipsize = TextUtils.TruncateAt.END
    }

    private val programView = TextView(activity).apply {
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val metaView = TextView(activity).apply {
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelSmall)
        setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        maxLines = MAX_META_LINES
        ellipsize = TextUtils.TruncateAt.END
    }

    private val noteView = TextView(activity).apply {
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        maxLines = MAX_NOTE_LINES
        ellipsize = TextUtils.TruncateAt.END
        isVisible = false
    }

    init {
        val marginSmall = activity.resources.getDimensionPixelSize(R.dimen.margin_small)
        val marginTiny = activity.resources.getDimensionPixelSize(R.dimen.margin_tiny)
        val dotPx = (STATUS_DOT_DP * activity.resources.displayMetrics.density).toInt()

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            statusDot,
            LinearLayout.LayoutParams(dotPx, dotPx).apply { marginEnd = marginSmall * DOUBLE_GAP },
        )
        headerRow.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))

        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        column.addView(headerRow, LinearLayout.LayoutParams(MATCH, WRAP))
        column.addView(programView, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginTiny })
        column.addView(metaView, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginSmall })
        column.addView(noteView, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginSmall })
        root.addView(column)
    }

    fun bind(
        target: RemoteControlTarget,
        status: RemoteSendOutcome.Answered?,
        selected: Boolean,
        onPick: () -> Unit,
    ) {
        val device = target.device
        val program = RemoteDeviceWords.program(activity, device.product)
        val presence = RemoteDeviceWords.presence(activity, device)
        val transport = RemoteDeviceWords.transport(activity, target.transport)
        val trusted = target.sealState == ExchangeSealState.TRUSTED

        title.text = device.deviceName
        programView.text = program
        metaView.text = activity.getString(R.string.external_control_target_meta, presence, transport)
        root.contentDescription = activity.getString(
            R.string.external_control_target_label,
            program,
            device.deviceName,
            presence,
            transport,
        )

        val dotAttr = if (device.isOnline) {
            androidx.appcompat.R.attr.colorPrimary
        } else {
            com.google.android.material.R.attr.colorOutline
        }
        statusDot.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(root, dotAttr))

        val density = activity.resources.displayMetrics.density
        if (selected) {
            root.strokeWidth = (SELECTED_STROKE_DP * density).toInt().coerceAtLeast(1)
            root.strokeColor = MaterialColors.getColor(root, androidx.appcompat.R.attr.colorPrimary)
            root.setCardBackgroundColor(
                MaterialColors.getColor(root, com.google.android.material.R.attr.colorSecondaryContainer)
            )
        } else {
            root.strokeWidth = (IDLE_STROKE_DP * density).toInt().coerceAtLeast(1)
            root.strokeColor = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOutlineVariant)
            root.setCardBackgroundColor(
                MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurface)
            )
        }

        root.isEnabled = trusted
        root.isClickable = trusted
        root.alpha = if (trusted) FULL_ALPHA else DISABLED_ALPHA
        root.setOnClickListener(if (trusted) ({ onPick() }) else null)

        val line = when (target.sealState) {
            ExchangeSealState.TRUSTED -> status?.let { RemoteTargetAnswerText.text(activity, it, device.product) }
            ExchangeSealState.E2E_MISSING -> ExchangeMessageText.twoParts(activity, ExchangeMessage.E2E_MISSING)
            ExchangeSealState.KEY_CHANGED -> ExchangeMessageText.twoParts(activity, ExchangeMessage.KEY_CHANGED)
        }
        noteView.isVisible = line != null
        noteView.text = line.orEmpty()
        noteView.setTextColor(
            MaterialColors.getColor(
                noteView,
                if (trusted) {
                    com.google.android.material.R.attr.colorOnSurfaceVariant
                } else {
                    androidx.appcompat.R.attr.colorError
                },
            )
        )
    }

    private companion object {
        const val STATUS_DOT_DP = 8
        const val SELECTED_STROKE_DP = 2
        const val IDLE_STROKE_DP = 1
        const val DOUBLE_GAP = 2
        const val MAX_TITLE_LINES = 2
        const val MAX_META_LINES = 2
        const val MAX_NOTE_LINES = 3
        const val FULL_ALPHA = 1f
        const val DISABLED_ALPHA = 0.65f
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
