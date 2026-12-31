package com.sza.fastmediasorter.domain.usecase.ticket

import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import javax.inject.Inject

/**
 * FMSAND-5828: where a ticket goes when the user has not just picked a destination - one rule for the form
 * and for a ticket the watch hands over.
 *
 * The computer creates the Drive inbox and writes its answers there, so only an edition with full Drive
 * access can use that route; every other edition starts at the direct channel. A network folder is never
 * chosen for the user: the app cannot tell an inbox from any other writable folder, and a ticket left in the
 * wrong one is lost without a sign.
 */
class ResolveTicketDestinationUseCase @Inject constructor(private val scopePolicy: GoogleDriveScopePolicy) {

    /** Whether this edition can deliver a ticket through Google Drive at all. */
    val driveOffered: Boolean get() = scopePolicy.supportsArbitraryFolderBrowse

    /** The [saved] destination while [choice] still holds it, else the default for this phone's accounts. */
    operator fun invoke(
        saved: TicketDestination?,
        choice: FeedbackFolderChoice,
        driveAccount: String?,
    ): TicketDestination = saved?.takeIf { isValid(it, choice) } ?: defaultDestination(choice, driveAccount)

    /** [destination] as it is, unchecked against folders and accounts; the default when null or not offered here. */
    fun offeredOrDefault(destination: TicketDestination?): TicketDestination = when {
        destination != null && (driveOffered || destination != TicketDestination.Drive) -> destination
        driveOffered -> TicketDestination.Drive
        else -> TicketDestination.ExchangeDirect
    }

    private fun isValid(destination: TicketDestination, choice: FeedbackFolderChoice): Boolean =
        when (destination) {
            TicketDestination.Drive -> driveOffered
            TicketDestination.ExchangeDirect -> choice.directConfigured
            is TicketDestination.Folder -> choice.folders.any { it.resourceId == destination.resourceId }
        }

    private fun defaultDestination(choice: FeedbackFolderChoice, driveAccount: String?): TicketDestination {
        val directReadyOrSole = choice.directReady || choice.folders.isEmpty()
        val preferDirect = choice.directConfigured && driveAccount == null && directReadyOrSole
        return if (preferDirect) TicketDestination.ExchangeDirect else offeredOrDefault(null)
    }
}
