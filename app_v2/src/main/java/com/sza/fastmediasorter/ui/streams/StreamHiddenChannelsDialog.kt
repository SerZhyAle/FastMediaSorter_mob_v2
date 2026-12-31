package com.sza.fastmediasorter.ui.streams

import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintIds
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintManager
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.util.showBoundToHost
import com.google.android.material.R as MaterialR

private const val HEADER_PADDING_HORIZONTAL_DP = 24
private const val HEADER_PADDING_TOP_DP = 24
private const val HEADER_PADDING_BOTTOM_DP = 8
private const val HINT_TOP_MARGIN_DP = 8
private const val DISMISS_TOUCH_TARGET_DP = 48

/**
 * S5508, STREAM-BANK 2.17 item AK: lets the user inspect and restore locally hidden catalog channels
 * without touching their pins, order, collections, or play history.
 *
 * Generic over the channel type so this UI file never names the storage row (S2103); the caller
 * supplies the title and receives back the item it passed in.
 */
object StreamHiddenChannelsDialog {

    fun <T> show(
        activity: AppCompatActivity,
        channels: List<T>,
        titleOf: (T) -> String,
        onUnhide: (T) -> Unit,
        onUnhideAll: () -> Unit,
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed || channels.isEmpty()) return null
        val titles = channels.map(titleOf).toTypedArray()
        val dialog = MaterialAlertDialogBuilder(activity)
            .setCustomTitle(buildHeaderView(activity))
            .setItems(titles) { _, index ->
                channels.getOrNull(index)?.let(onUnhide)
            }
            .setPositiveButton(R.string.streams_unhide_all) { _, _ -> onUnhideAll() }
            .setNegativeButton(R.string.close, null)
            .create()
        DialogKeyboardDelegate.applyTo(dialog) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
        }
        return dialog.showBoundToHost(activity)
    }

    // AlertDialog.Builder.setItems ignores setMessage, so the explanation sits in a custom title view
    // to keep 0-based item indices and standard D-pad list navigation intact (S5528).
    private fun buildHeaderView(activity: AppCompatActivity): View {
        val horizontalPadding = dpToPx(activity, HEADER_PADDING_HORIZONTAL_DP)
        val topPadding = dpToPx(activity, HEADER_PADDING_TOP_DP)
        val bottomPadding = dpToPx(activity, HEADER_PADDING_BOTTOM_DP)
        val hintTopMargin = dpToPx(activity, HINT_TOP_MARGIN_DP)

        val titleView = TextView(activity).apply {
            setText(R.string.streams_hidden_channels_title)
            val titleAppearance = resolveThemeAttr(activity, MaterialR.attr.textAppearanceTitleLarge)
            if (titleAppearance != 0) setTextAppearance(titleAppearance)
        }

        val hintView = TextView(activity).apply {
            setText(R.string.streams_hidden_channels_hint)
            val hintAppearance = resolveThemeAttr(activity, MaterialR.attr.textAppearanceBodyMedium)
            if (hintAppearance != 0) setTextAppearance(hintAppearance)
            val secondaryColorRes = resolveThemeAttr(activity, android.R.attr.textColorSecondary)
            if (secondaryColorRes != 0) {
                setTextColor(ContextCompat.getColorStateList(activity, secondaryColorRes))
            }
        }

        val hintManager = OneTimeHintManager(activity)
        val showHint = hintManager.consumeWithoutBinding(OneTimeHintIds.STREAMS_HIDDEN_CHANNELS)

        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(horizontalPadding, topPadding, horizontalPadding, bottomPadding)
            addView(
                titleView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            if (showHint) {
                addView(buildDismissibleHintRow(activity, hintView, hintManager, hintTopMargin))
            }
        }
    }

    private fun buildDismissibleHintRow(
        activity: AppCompatActivity,
        hintView: TextView,
        hintManager: OneTimeHintManager,
        topMarginPx: Int,
    ): View {
        val touchSize = dpToPx(activity, DISMISS_TOUCH_TARGET_DP)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = topMarginPx
            }
        }
        val closeButton = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_clear)
            contentDescription = activity.getString(R.string.close)
            isClickable = true
            isFocusable = true
            val rippleAttr = resolveThemeAttr(activity, android.R.attr.selectableItemBackgroundBorderless)
            if (rippleAttr != 0) setBackgroundResource(rippleAttr)
            val tintAttr = resolveThemeAttr(activity, android.R.attr.textColorSecondary)
            if (tintAttr != 0) imageTintList = ContextCompat.getColorStateList(activity, tintAttr)
            setOnClickListener {
                hintManager.dismissWithoutBinding(OneTimeHintIds.STREAMS_HIDDEN_CHANNELS)
                row.isVisible = false
            }
        }
        row.addView(
            hintView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(closeButton, LinearLayout.LayoutParams(touchSize, touchSize))
        return row
    }

    private fun resolveThemeAttr(activity: AppCompatActivity, attrRes: Int): Int {
        val typedValue = TypedValue()
        activity.theme.resolveAttribute(attrRes, typedValue, true)
        return typedValue.resourceId
    }

    private fun dpToPx(activity: AppCompatActivity, dp: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            activity.resources.displayMetrics,
        ).toInt()
}
