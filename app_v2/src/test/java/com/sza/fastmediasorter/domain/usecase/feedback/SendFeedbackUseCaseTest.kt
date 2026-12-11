package com.sza.fastmediasorter.domain.usecase.feedback

import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.TicketChannelRemote
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketInboxRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** FEEDBACK-COMPOSER 0.1 section 4: nothing leaves the form unless the owner chose a folder for it. */
class SendFeedbackUseCaseTest {

    private val inbox = mockk<TicketInboxRepository>()
    private val settings = mockk<SettingsRepository>()
    private val ticketChannel = mockk<TicketChannelRemote>()
    private val useCase = SendFeedbackUseCase(inbox, settings, ticketChannel)
    private val log = TicketAttachmentSource("content://logs", "logs.zip", "application/zip", TicketAttachmentRole.LOG)
    private val withFolder = AppSettings().withPrograms { copy(feedbackInboxResourceId = FOLDER_ID) }
    private val withDirect = AppSettings().withPrograms { copy(feedbackDirectChannel = true) }

    @Test
    fun `without a chosen folder nothing is staged`() = runTest {
        val current = AppSettings()
        every { settings.getSettings() } returns flowOf(current)

        val result = useCase("hello", listOf(log)).getOrThrow()

        assertNull(result.packetId)
        assertSame(current, result.settings)
        coVerify(exactly = 0) { inbox.stage(any()) }
    }

    @Test
    fun `with a folder the form is staged for it as a feedback packet`() = runTest {
        every { settings.getSettings() } returns flowOf(withFolder)
        val draft = slot<TicketDraft>()
        coEvery { inbox.stage(capture(draft)) } returns Result.success("p1")

        val result = useCase("hello", listOf(log)).getOrThrow()

        assertEquals("p1", result.packetId)
        assertEquals(
            TicketDraft(
                text = "hello",
                project = null,
                attachments = listOf(log),
                destination = TicketDestination.Folder(FOLDER_ID),
                origin = TicketOrigin.FEEDBACK,
            ),
            draft.captured,
        )
    }

    @Test
    fun `a failed staging is passed back to the form`() = runTest {
        every { settings.getSettings() } returns flowOf(withFolder)
        coEvery { inbox.stage(any()) } returns Result.failure(IOException("disk full"))

        assertTrue(useCase("hello", emptyList()).isFailure)
    }

    @Test
    fun `with direct channel selected and available the form stages an ExchangeDirect packet`() = runTest {
        every { settings.getSettings() } returns flowOf(withDirect)
        every { ticketChannel.available } returns flowOf(true)
        val draft = slot<TicketDraft>()
        coEvery { inbox.stage(capture(draft)) } returns Result.success("p-direct")

        val result = useCase("hello", listOf(log)).getOrThrow()

        assertEquals("p-direct", result.packetId)
        assertEquals(TicketDestination.ExchangeDirect, draft.captured.destination)
        assertEquals(TicketOrigin.FEEDBACK, draft.captured.origin)
    }

    @Test
    fun `with direct channel selected but unavailable nothing is staged`() = runTest {
        every { settings.getSettings() } returns flowOf(withDirect)
        every { ticketChannel.available } returns flowOf(false)

        val result = useCase("hello", listOf(log)).getOrThrow()

        assertNull(result.packetId)
        coVerify(exactly = 0) { inbox.stage(any()) }
    }

    private companion object {
        const val FOLDER_ID = 7L
    }
}
