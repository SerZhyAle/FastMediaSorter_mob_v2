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
 */
class TicketDestinationPickerManager(
    private val row: View,
    private val spinner: Spinner,
    private val addHint: View,
    private val directStatusView: TextView,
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
        val visible = choice.available || choice.directConfigured || selected != TicketDestination.Drive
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

        val folderDests = choice.folders.map { TicketDestination.Folder(it.resourceId) }.toMutableList()
        val folderLabels = choice.folders.map { knownFolderLabels.getValue(it.resourceId) }.toMutableList()
        if (selected is TicketDestination.Folder && folderDests.none { it.resourceId == selected.resourceId }) {
            folderDests += selected
            folderLabels += knownFolderLabels[selected.resourceId] ?: "#${selected.resourceId}"
        }

        val showDirect = choice.directConfigured || selected == TicketDestination.ExchangeDirect
        val directDest = if (showDirect) listOf(TicketDestination.ExchangeDirect) else emptyList()
        val nextDestinations = listOf(TicketDestination.Drive) + folderDests + directDest

        val driveLabel = context.getString(R.string.ticket_inbox_destination_drive)
        val directLabel = if (showDirect) {
            listOf(
                formatDirectLabel(
                    choice.directReceiverNames,
                    context.getString(R.string.ticket_inbox_destination_exchange_direct),
                ) { name -> context.getString(R.string.ticket_inbox_destination_exchange_direct_named, name) }
            )
        } else {
            emptyList()
        }
        val nextLabels = listOf(driveLabel) + folderLabels + directLabel
        if (nextDestinations != destinations || nextLabels != labels) {
            destinations = nextDestinations
            labels = nextLabels
            spinner.adapter =
                ArrayAdapter(context, AndroidR.layout.simple_spinner_item, nextLabels).apply {
                    setDropDownViewResource(AndroidR.layout.simple_spinner_dropdown_item)
                }
        }
        addHint.isVisible =
            choice.folders.isEmpty() && !choice.directConfigured && selected == TicketDestination.Drive
        renderDirectStatus(choice.directStatus, selected)
        rendered = selected
        val index = destinations.indexOf(selected).coerceAtLeast(0)
        if (spinner.selectedItemPosition != index) {
            spinner.setSelection(index, false)
        }
    }

    private fun renderDirectStatus(status: TicketDirectChannelStatus, selected: TicketDestination) {
        val messageRes = directStatusMessageRes(status, selected)
        directStatusView.isVisible = messageRes != null
        if (messageRes != null) {
            directStatusView.setText(messageRes)
        }
    }

    companion object {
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
