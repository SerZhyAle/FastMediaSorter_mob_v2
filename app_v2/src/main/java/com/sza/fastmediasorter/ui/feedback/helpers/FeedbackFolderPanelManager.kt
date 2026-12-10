package com.sza.fastmediasorter.ui.feedback.helpers

import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.FeedbackInputsPanelBinding
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketRefusalTextManager
import android.R as AndroidR

/**
 * S4573: the "folder on the computer" selector of the feedback form and the state line of the last packet
 * sent there. The first item is always "None", which leaves Send to.. as the only channel.
 */
class FeedbackFolderPanelManager(
    private val binding: FeedbackInputsPanelBinding,
    private val onChoose: (TicketDestination?) -> Unit,
) {

    private val context get() = binding.root.context
    private val row get() = binding.feedbackFolderRow
    private var destinations: List<TicketDestination?> = emptyList()
    private var labels: List<String> = emptyList()
    private var rendered: TicketDestination? = null

    init {
        row.feedbackFolderSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = destinations.getOrNull(position)
                // Setting the adapter reports a selection of its own; only a move off the rendered one is the owner's.
                if (chosen != rendered) {
                    rendered = chosen
                    onChoose(chosen)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    fun render(choice: FeedbackFolderChoice) {
        row.root.isVisible = choice.available
        if (!choice.available) return
        val folderDests = choice.folders.map { TicketDestination.Folder(it.resourceId) }
        val directDest = if (choice.directAvailable) listOf(TicketDestination.ExchangeDirect) else emptyList()
        val nextDestinations = listOf<TicketDestination?>(null) + folderDests + directDest
        val none = context.getString(R.string.feedback_folder_none)
        val folderLabels = choice.folders.map { folder ->
            if (folder.viaExchange) {
                context.getString(R.string.feedback_folder_via_exchange, folder.name)
            } else {
                folder.name
            }
        }
        val directLabel = if (choice.directAvailable) {
            listOf(context.getString(R.string.ticket_inbox_destination_exchange_direct))
        } else {
            emptyList()
        }
        val nextLabels = listOf(none) + folderLabels + directLabel
        val selected = choice.selectedDestination
        rendered = selected
        if (nextDestinations != destinations || nextLabels != labels) {
            destinations = nextDestinations
            labels = nextLabels
            row.feedbackFolderSpinner.adapter =
                ArrayAdapter(context, AndroidR.layout.simple_spinner_item, nextLabels).apply {
                    setDropDownViewResource(AndroidR.layout.simple_spinner_dropdown_item)
                }
        }
        row.feedbackFolderAddHint.isVisible = choice.folders.isEmpty() && !choice.directAvailable
        val index = destinations.indexOf(selected).coerceAtLeast(0)
        if (row.feedbackFolderSpinner.selectedItemPosition != index) {
            row.feedbackFolderSpinner.setSelection(index, false)
        }
        val line = choice.lastPacket?.let(::stateLine)
        row.feedbackFolderState.isVisible = line != null
        row.feedbackFolderState.text = line
    }

    private fun stateLine(entry: TicketOutboxEntry): String {
        val refusalText = TicketRefusalTextManager(context)
        return when (entry.state) {
            TicketOutboxState.QUEUED -> context.getString(R.string.feedback_state_queued)
            TicketOutboxState.WAITING ->
                if (entry.destination == TicketDestination.ExchangeDirect) {
                    context.getString(
                        R.string.ticket_inbox_state_direct_waiting,
                        refusalText.directWaitingLine(entry.failure),
                    )
                } else {
                    context.getString(R.string.feedback_state_waiting, entry.failure.orEmpty())
                }
            TicketOutboxState.SENT ->
                if (entry.destination == TicketDestination.ExchangeDirect) {
                    context.getString(R.string.ticket_inbox_state_direct_sent)
                } else {
                    context.getString(R.string.feedback_state_sent)
                }
            TicketOutboxState.RECEIVED -> context.getString(R.string.ticket_inbox_state_direct_received)
            TicketOutboxState.PROCESSED ->
                context.getString(R.string.feedback_state_processed, entry.tickets.joinToString(", "))
            TicketOutboxState.FAILED ->
                context.getString(R.string.feedback_state_failed, refusalText.line(entry.failure))
        }
    }
}
