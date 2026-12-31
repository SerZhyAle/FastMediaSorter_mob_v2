package com.sza.fastmediasorter.ui.settings.ticket.helpers

import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus
import android.R as AndroidR

/**
 * S4663 / S5554: the composer's destination selector. Keeps the computer entry visible while an exchange
 * account is configured (showing its own name or "My computer" plus any status hint) and never switches
 * the chosen destination back to Google Drive when availability drops while the form is open.
 *
 * FMSAND-5828: [driveOffered] is false in editions that cannot see the computer's Drive inbox.
 */
class TicketDestinationPickerManager(
    private val row: View,
    private val spinner: Spinner,
    private val addHint: View,
    private val directStatusView: TextView,
    private val driveOffered: Boolean,
    private val onChoose: (TicketDestination) -> Unit
) {

    private val context get() = row.context
    private var destinations: List<TicketDestination> = emptyList()
    private var labels: List<String> = emptyList()
    private var rendered: TicketDestination = TicketDestination.Drive
    private val knownFolderLabels = mutableMapOf<Long, String>()

    init {
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = destinations.getOrNull(position) ?: return
                // Setting the adapter reports a selection of its own; only a move off the rendered one is the owner's.
                if (chosen != rendered) {
                    rendered = chosen
                    onChoose(chosen)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    fun render(choice: FeedbackFolderChoice, selected: TicketDestination) {
        val visible = !driveOffered || choice.available || choice.directConfigured ||
            selected != TicketDestination.Drive
        row.isVisible = visible
        if (!visible) return

        choice.folders.forEach { folder ->
            val label = if (folder.viaExchange) {
                context.getString(R.string.feedback_folder_via_exchange, folder.name)
            } else {
                folder.name
            }
            knownFolderLabels[folder.resourceId] = label
        }

        val nextDestinations = offeredDestinations(choice, selected, driveOffered)
        val nextLabels = nextDestinations.map { labelOf(it, choice) }
        if (nextDestinations != destinations || nextLabels != labels) {
            destinations = nextDestinations
            labels = nextLabels
            spinner.adapter =
                ArrayAdapter(context, AndroidR.layout.simple_spinner_item, nextLabels).apply {
                    setDropDownViewResource(AndroidR.layout.simple_spinner_dropdown_item)
                }
        }
        addHint.isVisible = choice.folders.isEmpty() && !choice.directConfigured &&
            (!driveOffered || selected == TicketDestination.Drive)
        renderDirectStatus(choice.directStatus, selected)
        rendered = selected
        val index = destinations.indexOf(selected).coerceAtLeast(0)
        if (spinner.selectedItemPosition != index) {
            spinner.setSelection(index, false)
        }
    }

    private fun labelOf(destination: TicketDestination, choice: FeedbackFolderChoice): String = when (destination) {
        TicketDestination.Drive -> context.getString(R.string.ticket_inbox_destination_drive)
        is TicketDestination.Folder -> knownFolderLabels[destination.resourceId] ?: "#${destination.resourceId}"
        TicketDestination.ExchangeDirect ->
            formatDirectLabel(
                choice.directReceiverNames,
                context.getString(R.string.ticket_inbox_destination_exchange_direct),
            ) { name -> context.getString(R.string.ticket_inbox_destination_exchange_direct_named, name) }
    }

    private fun renderDirectStatus(status: TicketDirectChannelStatus, selected: TicketDestination) {
        val messageRes = directStatusMessageRes(status, selected)
        directStatusView.isVisible = messageRes != null
        if (messageRes != null) {
            directStatusView.setText(messageRes)
        }
    }

    companion object {
        /**
         * The rows of the selector in order. Without the Drive route the computer is the default, so it is listed
         * even before an exchange account exists; a [selected] folder that is gone keeps its row.
         */
        fun offeredDestinations(
            choice: FeedbackFolderChoice,
            selected: TicketDestination,
            driveOffered: Boolean,
        ): List<TicketDestination> {
            val folders = choice.folders.map { TicketDestination.Folder(it.resourceId) }
            val goneFolder = (selected as? TicketDestination.Folder)?.takeIf { it !in folders }
            val showDirect = !driveOffered || choice.directConfigured || selected == TicketDestination.ExchangeDirect
            return buildList {
                if (driveOffered) add(TicketDestination.Drive)
                addAll(folders)
                if (goneFolder != null) add(goneFolder)
                if (showDirect) add(TicketDestination.ExchangeDirect)
            }
        }

        @StringRes
        fun directStatusMessageRes(status: TicketDirectChannelStatus, selected: TicketDestination): Int? {
            if (selected != TicketDestination.ExchangeDirect) return null
            return when (status) {
                TicketDirectChannelStatus.NoReceiver,
                TicketDirectChannelStatus.NotConfigured -> R.string.ticket_inbox_direct_reason_no_receiver
                TicketDirectChannelStatus.Unreachable -> R.string.ticket_inbox_direct_reason_unavailable
                is TicketDirectChannelStatus.Ready -> null
            }
        }

        /** Formats the direct computer label with the receiver name when a single ready PC is known. */
        fun formatDirectLabel(
            receiverNames: List<String>,
            fallback: String,
            namedLabel: (String) -> String = { name -> "$fallback ($name)" },
        ): String = receiverNames.singleOrNull()?.trim()?.ifEmpty { null }?.let(namedLabel) ?: fallback

        /**
         * S5554: omits the project code when the project's name is unique in the list, appending ` (key)`
         * only when two projects share the same name or falling back to `key` if the name is blank.
         */
        fun formatProjectLabels(projects: List<TicketProject>): List<String> {
            val counts = projects
                .map { it.name.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .groupingBy { it }
                .eachCount()
            return projects.map { project ->
                val name = project.name.trim()
                when {
                    name.isEmpty() -> project.key
                    (counts[name.lowercase()] ?: 0) > 1 -> "$name (${project.key})"
                    else -> name
                }
            }
        }
    }
}
