package com.sza.fastmediasorter.ui.broadcast.helpers

import android.view.View
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.broadcast.BroadcastSourceController
import com.sza.fastmediasorter.broadcast.BroadcastState
import com.sza.fastmediasorter.domain.exchange.ExchangeCastCoordinator
import com.sza.fastmediasorter.domain.model.ExchangeCastResult
import com.sza.fastmediasorter.domain.model.ExchangeCastTarget
import com.sza.fastmediasorter.domain.model.ExchangeDeviceBroadcast
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.ui.common.support.MediaExchangePortalLinks
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * S4116 phase 07, strategic 6.4: the broadcast panel's "Cast to my devices" - a multi-select list of the receivers
 * that can play this broadcast, with presence in words, one `cast` per chosen receiver, and every `cast-result`
 * explained (item R). Shown while a live broadcast has an outgoing exchange entry to travel on.
 */
class BroadcastCastManager @Inject constructor(
    private val coordinator: ExchangeCastCoordinator,
    private val controller: BroadcastSourceController,
) {

    private var available = false
    private var watchedAvailable = false
    private var live = false
    private var listing = false
    private var names: Map<String, String> = emptyMap()

    fun setup(activity: AppCompatActivity, button: MaterialButton) {
        button.setOnClickListener { openPicker(activity, button) }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    coordinator.castAvailable.collect {
                        available = it
                        render(button)
                    }
                }
                launch {
                    controller.state.collect {
                        live = it is BroadcastState.Live
                        render(button)
                    }
                }
                launch { coordinator.results.collect { showResult(activity, it) } }
            }
        }
    }

    /** Observes cast availability and `cast-result` feedback for screens watching other devices' broadcasts. */
    fun bindWatchedBroadcasts(activity: AppCompatActivity, onAvailableChanged: (Boolean) -> Unit = {}) {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    coordinator.anyCastAvailable.collect { canCast ->
                        watchedAvailable = canCast
                        onAvailableChanged(canCast)
                    }
                }
                launch { coordinator.results.collect { showResult(activity, it) } }
            }
        }
    }

    /** True when [url] is an active exchange broadcast playback session on a producing account entry. */
    fun canCastPlaybackUrl(url: String): Boolean {
        val session = BroadcastPlaybackSessions.forUrl(url)
        return session?.broadcastId != null && watchedAvailable && coordinator.canCastEntryNow(session.entryKey)
    }

    /** Opens the exchange receiver picker for another device's live [item] from the Streams list. */
    fun openPickerForBroadcast(activity: AppCompatActivity, item: ExchangeDeviceBroadcast) {
        if (!item.playable || listing) return
        launchPicker(
            activity = activity,
            loadTargets = {
                coordinator.castTargetsForBroadcast(
                    broadcastId = item.broadcastId,
                    entryKey = item.entryKey,
                    descriptorJson = item.descriptorJson,
                )
            },
            sendCast = { chosen -> coordinator.castBroadcast(item.broadcastId, item.entryKey, chosen) },
        )
    }

    /**
     * Opens the exchange receiver picker if [url] plays a castable exchange broadcast; returns false so the
     * caller can fall back to Google Cast for ordinary media.
     */
    fun openPickerForPlaybackUrl(activity: AppCompatActivity, url: String): Boolean {
        val session = BroadcastPlaybackSessions.forUrl(url)
        val broadcastId = session?.broadcastId
        val handled = session != null && broadcastId != null && coordinator.canCastEntryNow(session.entryKey)
        if (handled && !listing) {
            launchPicker(
                activity = activity,
                loadTargets = { coordinator.castTargetsForSession(session) },
                sendCast = { chosen -> coordinator.castBroadcast(broadcastId, session.entryKey, chosen) },
            )
        }
        return handled
    }

    private fun render(button: MaterialButton) {
        button.visibility = if (available && live) View.VISIBLE else View.GONE
        button.isEnabled = !listing
    }

    private fun openPicker(activity: AppCompatActivity, button: MaterialButton) {
        if (listing) return
        launchPicker(
            activity = activity,
            onListingChanged = { render(button) },
            loadTargets = { coordinator.castTargets() },
            sendCast = { chosen -> coordinator.cast(chosen) },
        )
    }

    private fun launchPicker(
        activity: AppCompatActivity,
        onListingChanged: () -> Unit = {},
        loadTargets: suspend () -> List<ExchangeCastTarget>?,
        sendCast: suspend (List<String>) -> Int,
    ) {
        listing = true
        onListingChanged()
        activity.lifecycleScope.launch {
            val targets = try {
                loadTargets()
            } finally {
                listing = false
                onListingChanged()
            }
            when {
                targets == null -> toast(activity, R.string.exchange_cast_list_failed)
                targets.isEmpty() -> toast(activity, R.string.exchange_cast_no_receivers)
                else -> showChoice(activity, targets, sendCast)
            }
        }
    }

    private fun showChoice(
        activity: AppCompatActivity,
        targets: List<ExchangeCastTarget>,
        sendCast: suspend (List<String>) -> Int,
    ) {
        names = targets.associate { it.deviceId to it.name }
        val labels = targets.map { target ->
            val presence = activity.getString(
                if (target.online) R.string.exchange_devices_device_online else R.string.exchange_devices_device_offline
            )
            val detail = target.product.takeIf(String::isNotBlank)?.let { product ->
                activity.getString(
                    R.string.exchange_devices_device_details,
                    RemoteDeviceWords.program(activity, product),
                    presence,
                )
            } ?: presence
            "${target.name} - $detail"
        }.toTypedArray()
        val checked = BooleanArray(targets.size)
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.exchange_cast_pick_title)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton(R.string.exchange_cast_send) { _, _ ->
                val chosen = targets.filterIndexed { index, _ -> checked[index] }.map { it.deviceId }
                if (chosen.isEmpty()) {
                    toast(activity, R.string.exchange_cast_nothing_chosen)
                } else {
                    activity.lifecycleScope.launch { onSent(activity, sendCast(chosen), chosen.size) }
                }
            }
            .setNeutralButton(R.string.exchange_portal_link_broadcast) { _, _ ->
                MediaExchangePortalLinks.open(activity, MediaExchangePortalLinks.Page.BROADCAST_RECEIVE)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    private fun onSent(activity: AppCompatActivity, sent: Int, chosen: Int) {
        if (sent < chosen) {
            toast(activity, R.string.exchange_cast_send_failed)
        } else {
            Toast.makeText(activity, activity.getString(R.string.exchange_cast_sent, sent), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showResult(activity: AppCompatActivity, result: ExchangeCastResult) {
        val name = names[result.receiverDeviceId] ?: activity.getString(R.string.exchange_cast_unknown_device)
        val text = if (result.accepted) {
            activity.getString(R.string.exchange_cast_result_accepted, name)
        } else {
            activity.getString(
                R.string.exchange_failure_named,
                name,
                activity.getString(ExchangeMessageText.what(ExchangeMessage.ofCast(result.reason))),
            )
        }
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }

    private fun toast(activity: AppCompatActivity, @StringRes text: Int) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }
}
