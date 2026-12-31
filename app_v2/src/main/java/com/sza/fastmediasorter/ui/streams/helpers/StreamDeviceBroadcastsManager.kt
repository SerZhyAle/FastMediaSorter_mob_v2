package com.sza.fastmediasorter.ui.streams.helpers

import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.broadcast.BroadcastMode
import com.sza.fastmediasorter.databinding.ItemDeviceBroadcastRowBinding
import com.sza.fastmediasorter.domain.model.ExchangeDeviceBroadcast
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import com.sza.fastmediasorter.ui.streams.DeviceBroadcastsSectionState

/**
 * Renders the "Broadcasts of my devices" section of the streams list (S4116 phase 07): a header that opens and
 * closes it, a status line, and one row per broadcast. Rows are plain views - the list is a handful of live
 * broadcasts, never a catalog - and every action is D-pad and TalkBack reachable through its own focus.
 *
 * S4626: the header is a [com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader] that the screen
 * registers with the shared collapsible-section manager, which restores the remembered state; the directory watch
 * follows that state in the view model, and this class only draws what [render] is given.
 */
class StreamDeviceBroadcastsManager(
    private val section: View,
    private val status: TextView,
    private val list: LinearLayout,
    private val portalLink: View,
    private val onChosen: (ExchangeDeviceBroadcast) -> Unit,
    private val onKeep: (ExchangeDeviceBroadcast) -> Unit,
    private val onCast: (ExchangeDeviceBroadcast) -> Unit = {},
    onPortalLink: () -> Unit,
) {

    // Rows stay bound to their items across store emissions: the list is rebuilt only when the shown items
    // differ by value, so an emission that flips just pending/incomplete keeps the focused row alive (C37).
    private var renderedItems: List<ExchangeDeviceBroadcast> = emptyList()
    private var castAvailable: Boolean = false
    private var lastState: DeviceBroadcastsSectionState? = null

    init {
        portalLink.setOnClickListener { onPortalLink() }
    }

    fun setAvailable(available: Boolean) {
        section.isVisible = available
    }

    fun setCastAvailable(available: Boolean) {
        if (castAvailable == available) return
        castAvailable = available
        renderedItems = emptyList()
        lastState?.let(::render)
    }

    fun render(state: DeviceBroadcastsSectionState) {
        lastState = state
        val listed = state.listed.takeIf { state.expanded }
        val items = listed?.items.orEmpty()
        val statusText = statusTextRes(state)
        status.isVisible = statusText != null
        statusText?.let(status::setText)
        portalLink.isVisible = state.expanded
        list.isVisible = items.isNotEmpty()
        if (items != renderedItems) {
            list.removeAllViews()
            items.forEach { list.addView(row(it)) }
            renderedItems = items
        }
    }

    private fun row(item: ExchangeDeviceBroadcast): View {
        val context = list.context
        val row = ItemDeviceBroadcastRowBinding.inflate(LayoutInflater.from(context), list, false)
        row.tvBroadcastTitle.text = item.title?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.streams_device_broadcast_untitled)
        val parts = listOfNotNull(
            item.deviceName?.takeIf { it.isNotBlank() },
            item.deviceProduct?.takeIf { it.isNotBlank() }?.let { RemoteDeviceWords.program(context, it) },
            context.getString(modeLabelRes(item.mode)),
            problemLabel(item)?.let { context.getString(it) },
        )
        row.tvBroadcastDetails.text = parts.joinToString(DETAILS_SEPARATOR)
        row.broadcastRowPlayArea.setOnClickListener { onChosen(item) }
        val showCast = item.playable && castAvailable
        row.btnBroadcastCast.isVisible = showCast
        row.btnBroadcastKeep.isVisible = item.playable
        row.broadcastRowPlayArea.nextFocusRightId = when {
            showCast -> R.id.btnBroadcastCast
            item.playable -> R.id.btnBroadcastKeep
            else -> View.NO_ID
        }
        row.btnBroadcastKeep.nextFocusLeftId =
            if (showCast) R.id.btnBroadcastCast else R.id.broadcastRowPlayArea
        if (showCast) {
            TooltipCompat.setTooltipText(
                row.btnBroadcastCast,
                context.getString(R.string.exchange_cast_send),
            )
            row.btnBroadcastCast.setOnClickListener { onCast(item) }
        }
        if (item.playable) {
            TooltipCompat.setTooltipText(
                row.btnBroadcastKeep,
                context.getString(R.string.streams_device_broadcast_keep),
            )
            row.btnBroadcastKeep.setOnClickListener { onKeep(item) }
        }
        return row.root
    }

    // Item CI: a record whose box did not open says why; a mode this build cannot play says that.
    @StringRes
    private fun problemLabel(item: ExchangeDeviceBroadcast): Int? = when {
        item.sealNotice != null -> ExchangeMessageText.what(item.sealNotice)
        !item.playable -> R.string.streams_device_broadcast_unsupported
        else -> null
    }

    companion object {
        private const val DETAILS_SEPARATOR = " - "

        // Unreachable stores must not report "other devices are not broadcasting": absence is only proven when
        // every store answered cleanly.
        @StringRes
        internal fun statusTextRes(state: DeviceBroadcastsSectionState): Int? {
            if (!state.expanded) return null
            val listed = state.listed
            val items = listed?.items.orEmpty()
            return when {
                listed == null || (items.isEmpty() && listed.pending) -> R.string.streams_device_broadcasts_loading
                items.isEmpty() && listed.incomplete -> R.string.exchange_directory_some_unreachable
                items.isEmpty() -> R.string.streams_device_broadcasts_empty
                listed.incomplete -> R.string.exchange_directory_some_unreachable
                else -> null
            }
        }

        // Another device's broadcast can be a PC window, screen or file, never necessarily a camera.
        @StringRes
        internal fun modeLabelRes(mode: String): Int = when (mode) {
            BroadcastMode.AUDIO_ONLY.name -> R.string.broadcast_entry_mode_audio_only
            BroadcastMode.VIDEO_ONLY.name -> R.string.streams_device_broadcast_mode_video_only
            else -> R.string.streams_device_broadcast_mode_video_audio
        }
    }
}
