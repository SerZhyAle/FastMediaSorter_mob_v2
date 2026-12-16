package com.sza.fastmediasorter.ui.feedback

import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.feedback.FeedbackSendResult
import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketLimitException
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketManifest
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource
import com.sza.fastmediasorter.domain.ticket.TicketDeliveryReport
import com.sza.fastmediasorter.domain.usecase.feedback.AttachFeedbackLogsUseCase
import com.sza.fastmediasorter.domain.usecase.feedback.ObserveFeedbackFoldersUseCase
import com.sza.fastmediasorter.domain.usecase.feedback.SelectFeedbackFolderUseCase
import com.sza.fastmediasorter.domain.usecase.feedback.SendFeedbackUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.DeliverQueuedTicketsUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/** FEEDBACK-COMPOSER 0.1 section 4: empty-form guard, form retention and the two log-attachment notices. */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedbackComposerViewModelTest {

    @get:Rule val mainDispatcherRule = MainDispatcherRule()

    private val sendFeedback = mockk<SendFeedbackUseCase>()
    private val selectFolder = mockk<SelectFeedbackFolderUseCase>()
    private val attachFeedbackLogs = mockk<AttachFeedbackLogsUseCase>()
    private val deliverQueued = mockk<DeliverQueuedTicketsUseCase>()
    private val observeFolders = mockk<ObserveFeedbackFoldersUseCase>()
    private val settings = AppSettings()

    private val picture = TicketAttachmentSource("content://a", "a.png", "image/png", TicketAttachmentRole.LOG)
    private val archive = picture.copy(uri = "content://logs", displayName = "logs.zip", mimeType = "application/zip")

    @Test
    fun `an empty form is refused without calling the send channel`() = runTest {
        val viewModel = viewModel()

        viewModel.send("   ")
        advanceUntilIdle()

        assertEquals(FeedbackNotice.Empty, viewModel.state.value.notice)
        assertNull(viewModel.state.value.handoff)
        coVerify(exactly = 0) { sendFeedback(any(), any()) }
    }

    @Test
    fun `a hand-off without a staged packet keeps the form`() = runTest {
        sends(Result.success(FeedbackSendResult(packetId = null, settings = settings)))
        val viewModel = viewModel()
        viewModel.addAttachments(listOf(picture))

        viewModel.send(" hello ")
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals(listOf(picture), state.attachments)
        assertNull(state.notice)
        assertEquals("hello", state.handoff?.text)
        assertFalse(state.handoff!!.clearForm)
        coVerify(exactly = 0) { deliverQueued() }
    }

    @Test
    fun `a staged packet clears the form and starts delivery`() = runTest {
        sends(Result.success(FeedbackSendResult(packetId = "p1", settings = settings)))
        coEvery { deliverQueued() } returns TicketDeliveryReport(delivered = 1, waiting = 0)
        val viewModel = viewModel()
        viewModel.addAttachments(listOf(picture))

        viewModel.send("")
        advanceUntilIdle()

        val state = viewModel.state.value
        assertTrue(state.attachments.isEmpty())
        assertEquals(FeedbackNotice.Queued, state.notice)
        assertEquals(listOf(picture), state.handoff?.attachments)
        assertTrue(state.handoff!!.clearForm)
        coVerify(exactly = 1) { deliverQueued() }
    }

    @Test
    fun `a failed staging keeps the form and names the reason`() = runTest {
        sends(Result.failure(IOException(REASON)))
        val viewModel = viewModel()
        viewModel.addAttachments(listOf(picture))

        viewModel.send("hello")
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals(listOf(picture), state.attachments)
        assertEquals(FeedbackNotice.StageFailed(REASON), state.notice)
        assertNull(state.handoff)
        assertFalse(state.busy)
    }

    @Test
    fun `an empty log set is reported and attaches nothing`() = runTest {
        coEvery { attachFeedbackLogs() } returns null
        val viewModel = viewModel()

        viewModel.attachLogs()
        advanceUntilIdle()

        assertEquals(FeedbackNotice.NoLogs, viewModel.state.value.notice)
        assertTrue(viewModel.state.value.attachments.isEmpty())
        assertFalse(viewModel.state.value.buildingLogs)
    }

    @Test
    fun `a failed archive build is its own notice and attaches nothing`() = runTest {
        coEvery { attachFeedbackLogs() } throws AttachFeedbackLogsUseCase.ArchiveBuildFailed()
        val viewModel = viewModel()

        viewModel.attachLogs()
        advanceUntilIdle()

        assertEquals(FeedbackNotice.LogsFailed, viewModel.state.value.notice)
        assertTrue(viewModel.state.value.attachments.isEmpty())
        assertFalse(viewModel.state.value.buildingLogs)
    }

    @Test
    fun `a built archive joins the attachments and each one can be removed`() = runTest {
        coEvery { attachFeedbackLogs() } returns archive
        val viewModel = viewModel()
        viewModel.addAttachments(listOf(picture))

        viewModel.attachLogs()
        advanceUntilIdle()
        assertEquals(listOf(picture, archive), viewModel.state.value.attachments)

        viewModel.removeAttachment(picture.uri)

        assertEquals(listOf(archive), viewModel.state.value.attachments)
    }

    @Test
    fun `choosing ExchangeDirect saves the direct destination`() = runTest {
        coEvery { selectFolder(TicketDestination.ExchangeDirect) } returns Unit
        val viewModel = viewModel()

        viewModel.chooseFolder(TicketDestination.ExchangeDirect)
        advanceUntilIdle()

        coVerify(exactly = 1) { selectFolder(TicketDestination.ExchangeDirect) }
    }

    @Test
    fun `sending feedback over the size limit posts PacketTooLarge and preserves the form`() = runTest {
        sends(Result.failure(TicketPacketLimitException.TooLarge(OVER_LIMIT_BYTES)))
        val viewModel = viewModel()
        viewModel.addAttachments(listOf(picture))

        viewModel.send("hello")
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals(listOf(picture), state.attachments)
        assertEquals(FeedbackNotice.PacketTooLarge(MAX_MIB, EXPECTED_EXCESS_MIB), state.notice)
        assertNull(state.handoff)
        assertFalse(state.busy)
    }

    @Test
    fun `sending feedback with too many files posts TooManyFiles and preserves the form`() = runTest {
        val count = TicketPacketManifest.MAX_FILES + EXTRA_FILES
        sends(Result.failure(TicketPacketLimitException.TooManyFiles(count)))
        val viewModel = viewModel()
        viewModel.addAttachments(listOf(picture))

        viewModel.send("hello")
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals(listOf(picture), state.attachments)
        assertEquals(FeedbackNotice.TooManyFiles(TicketPacketManifest.MAX_FILES, EXTRA_FILES), state.notice)
        assertNull(state.handoff)
        assertFalse(state.busy)
    }

    private fun sends(result: Result<FeedbackSendResult>) {
        coEvery { sendFeedback(any(), any()) } returns result
    }

    private fun viewModel(): FeedbackComposerViewModel {
        every { observeFolders() } returns flowOf(FeedbackFolderChoice())
        return FeedbackComposerViewModel(sendFeedback, selectFolder, attachFeedbackLogs, deliverQueued, observeFolders)
    }

    private companion object {
        const val REASON = "disk full"
        const val BYTES_PER_MIB = 1024L * 1024L
        const val MAX_MIB = 200
        const val OVER_LIMIT_BYTES = 205L * BYTES_PER_MIB
        const val EXPECTED_EXCESS_MIB = 5
        const val EXTRA_FILES = 2
    }
}
