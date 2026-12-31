package com.sza.fastmediasorter.domain.usecase.ticket

import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolder
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

/** FMSAND-5828: Google Drive is a destination only in an edition that can see the computer's inbox there. */
class ResolveTicketDestinationUseCaseTest {

    private val fullDrive = useCase(fullDriveAccess = true)
    private val driveFile = useCase(fullDriveAccess = false)

    private val nas = FeedbackFolder(NAS_ID, "NAS", viaExchange = false)
    private val nothing = FeedbackFolderChoice()
    private val folderOnly = FeedbackFolderChoice(available = true, folders = listOf(nas))
    private val directReady = FeedbackFolderChoice(
        available = true,
        folders = listOf(nas),
        directAvailable = true,
        directStatus = TicketDirectChannelStatus.Ready(listOf("PC")),
    )

    private fun useCase(fullDriveAccess: Boolean) = ResolveTicketDestinationUseCase(
        mockk<GoogleDriveScopePolicy> { every { supportsArbitraryFolderBrowse } returns fullDriveAccess }
    )

    @Test
    fun `an edition with full Drive access keeps the rules it had`() {
        assertEquals(TicketDestination.Drive, fullDrive(null, nothing, null))
        assertEquals(TicketDestination.Drive, fullDrive(TicketDestination.Drive, directReady, null))
        assertEquals(TicketDestination.Drive, fullDrive(null, directReady, ACCOUNT))
        assertEquals(TicketDestination.ExchangeDirect, fullDrive(null, directReady, null))
        assertEquals(TicketDestination.Drive, fullDrive.offeredOrDefault(null))
        assertEquals(TicketDestination.Drive, fullDrive.offeredOrDefault(TicketDestination.Drive))
    }

    @Test
    fun `an edition limited to its own Drive files never answers Drive`() {
        val choices = listOf(nothing, folderOnly, directReady)
        choices.forEach { choice ->
            listOf(null, ACCOUNT).forEach { account ->
                assertEquals(TicketDestination.ExchangeDirect, driveFile(null, choice, account))
                assertEquals(TicketDestination.ExchangeDirect, driveFile(TicketDestination.Drive, choice, account))
            }
        }
        assertEquals(TicketDestination.ExchangeDirect, driveFile.offeredOrDefault(null))
        assertEquals(TicketDestination.ExchangeDirect, driveFile.offeredOrDefault(TicketDestination.Drive))
    }

    @Test
    fun `a folder is used only when the user saved it and it still exists`() {
        val saved = TicketDestination.Folder(NAS_ID)
        assertEquals(saved, driveFile(saved, folderOnly, null))
        assertEquals(TicketDestination.ExchangeDirect, driveFile(saved, nothing, null))
        assertEquals(TicketDestination.Drive, fullDrive(saved, nothing, null))
        assertEquals(saved, driveFile.offeredOrDefault(saved))
    }

    private companion object {
        const val NAS_ID = 7L
        const val ACCOUNT = "owner@example.com"
    }
}
