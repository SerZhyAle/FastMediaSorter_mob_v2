package com.sza.fastmediasorter.ui.settings.ticket.helpers

import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import android.R as AndroidR

/**
 * S4663: the composer's destination selector. Google Drive first and selected by default, then the
 * writable network folders the feedback form also offers, exchange-reached first, then the direct
 * exchange channel when available. A destination that no longer exists falls back to Drive here,
 * visibly; a packet already staged keeps its target - staged targeting is the delivery's.
 */
class TicketDestinationPickerManager(
    private val row: View,
    private val spinner: Spinner,
    private val addHint: View,
    private val onChoose: (TicketDestination) -> Unit
) {

    private val context get() = row.context
    private var destinations: List<TicketDestination> = emptyList()
    private var labels: List<String> = emptyList()
    private var rendered: TicketDestination = TicketDestination.Drive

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
        row.isVisible = choice.available
        if (!choice.available) return
        val folderDests = choice.folders.map { TicketDestination.Folder(it.resourceId) }
        val directDest = if (choice.directAvailable) listOf(TicketDestination.ExchangeDirect) else emptyList()
        val nextDestinations = listOf(TicketDestination.Drive) + folderDests + directDest
        val driveLabel = context.getString(R.string.ticket_inbox_destination_drive)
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
        val nextLabels = listOf(driveLabel) + folderLabels + directLabel
        if (nextDestinations != destinations || nextLabels != labels) {
            destinations = nextDestinations
            labels = nextLabels
            spinner.adapter =
                ArrayAdapter(context, AndroidR.layout.simple_spinner_item, nextLabels).apply {
                    setDropDownViewResource(AndroidR.layout.simple_spinner_dropdown_item)
                }
        }
        addHint.isVisible = choice.folders.isEmpty() && !choice.directAvailable
        val effective = if (selected in destinations) selected else TicketDestination.Drive
        if (effective != selected) {
            // The chosen destination is gone, so the selector falls back to Drive instead of targeting a ghost.
            onChoose(effective)
        }
        rendered = effective
        val index = destinations.indexOf(effective).coerceAtLeast(0)
        if (spinner.selectedItemPosition != index) {
            spinner.setSelection(index, false)
        }
    }
}
