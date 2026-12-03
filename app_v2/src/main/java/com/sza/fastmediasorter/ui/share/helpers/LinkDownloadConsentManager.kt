package com.sza.fastmediasorter.ui.share.helpers

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.usecase.link.LinkDestinationOverride
import com.sza.fastmediasorter.util.showBoundToHost
import timber.log.Timber

/** A configured destination the received link may be saved into. */
data class LinkDestinationOption(val resourceId: Long, val name: String)

/** What the consent dialog offers besides Downloads; a null [preselectedId] preselects Downloads. */
data class LinkDestinationOptions(val destinations: List<LinkDestinationOption>, val preselectedId: Long?)

/** S5123: the text that came with the links, shown beside them and saveable instead of downloading. */
data class LinkMessage(val preview: String, val onSaveAsFile: () -> Unit)

/**
 * S5122: SYSTEM-SHARING rule 4 - a link received from another app is shown together with its
 * destination and is fetched only after the person confirms it. Declining, Back and an outside
 * tap all end in [onDeclined]; no path here starts a request by itself.
 */
class LinkDownloadConsentManager(
    private val activity: Activity,
    private val dialogContext: Context,
    private val urls: List<String>,
    private val options: LinkDestinationOptions,
    private val message: LinkMessage?,
    private val onConfirmed: (encodedDestination: Long) -> Unit,
    private val onDeclined: () -> Unit,
) {
    private var selectedId: Long? = options.preselectedId

    fun show() {
        val title = if (urls.size == 1) {
            R.string.receive_share_link_confirm_title
        } else {
            R.string.receive_share_link_confirm_title_many
        }
        var dialog: AlertDialog? = null
        val builder = MaterialAlertDialogBuilder(dialogContext)
            .setTitle(title)
            .setMessage(body())
            .setPositiveButton(R.string.download) { _, _ ->
                Timber.i("LinkDownloadConsentManager: confirmed count=%d", urls.size)
                onConfirmed(LinkDestinationOverride(selectedId).encode())
            }
            .setNeutralButton(R.string.receive_share_link_change_destination) { _, _ -> showDestinationPicker() }
            .setNegativeButton(R.string.cancel) { _, _ -> onDeclined() }
            .setOnCancelListener { onDeclined() }
        // The three dialog buttons are taken, so keeping the message is a control inside the dialog.
        message?.let { kept ->
            builder.setView(
                saveMessageControl {
                    dialog?.dismiss()
                    kept.onSaveAsFile()
                },
            )
        }
        dialog = builder.showBoundToHost(activity)
    }

    private fun saveMessageControl(onClick: () -> Unit): View {
        val button = MaterialButton(dialogContext, null, androidx.appcompat.R.attr.borderlessButtonStyle)
        button.setText(R.string.receive_share_message_save_as_file)
        button.setOnClickListener { onClick() }
        return FrameLayout(dialogContext).apply {
            val side = resources.getDimensionPixelSize(R.dimen.padding_large)
            setPadding(side, 0, side, 0)
            addView(
                button,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.START,
                ),
            )
        }
    }

    private fun showDestinationPicker() {
        val ids = listOf<Long?>(null) + options.destinations.map { it.resourceId }
        val labels = listOf(downloadsLabel()) + options.destinations.map { it.name }
        MaterialAlertDialogBuilder(dialogContext)
            .setTitle(R.string.receive_share_link_destination_title)
            .setSingleChoiceItems(labels.toTypedArray(), ids.indexOf(selectedId)) { dialog, which ->
                selectedId = ids[which]
                dialog.dismiss()
                show()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> show() }
            .setOnCancelListener { show() }
            .showBoundToHost(activity)
    }

    private fun body(): String {
        val listed = urls.take(MAX_LISTED_URLS).joinToString("\n")
        val hidden = urls.size - MAX_LISTED_URLS
        val overflow = if (hidden > 0) {
            "\n" + dialogContext.getString(R.string.receive_share_link_more, hidden)
        } else {
            ""
        }
        val destination = options.destinations.firstOrNull { it.resourceId == selectedId }?.name
            ?: downloadsLabel()
        val saveTo = dialogContext.getString(R.string.receive_share_link_destination, destination)
        val kept = message?.let { "\n\n" + dialogContext.getString(R.string.receive_share_link_message, it.preview) }
        return "$listed$overflow${kept.orEmpty()}\n\n$saveTo"
    }

    private fun downloadsLabel(): String = dialogContext.getString(R.string.receive_share_link_destination_downloads)

    companion object {
        // A shared text can carry thousands of links; the dialog lists the first ones and counts the rest.
        private const val MAX_LISTED_URLS = 20

        /**
         * True only for an intent this app built against the receiver class itself. The class is not
         * exported, so every other sender arrives through one of its exported share aliases and the
         * intent names that alias instead.
         */
        fun isInAppIntent(activity: Activity): Boolean =
            activity.intent?.component?.className == activity.javaClass.name

        /** The destination a "Sign in" notification carries over from the confirmed run, if it had one. */
        fun destinationFrom(intent: Intent?, key: String): Long? =
            intent?.takeIf { it.hasExtra(key) }?.getLongExtra(key, 0L)
    }
}
