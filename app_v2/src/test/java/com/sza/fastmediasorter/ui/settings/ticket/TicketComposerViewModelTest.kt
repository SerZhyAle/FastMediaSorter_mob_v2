package com.sza.fastmediasorter.ui.settings.ticket

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleScope
import com.sza.fastmediasorter.domain.identity.IdentityFailureReason
import com.sza.fastmediasorter.domain.identity.IdentitySignInResult
import com.sza.fastmediasorter.domain.identity.PrimaryGoogleAccount
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolder
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketLimitException
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketManifest
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus
import com.sza.fastmediasorter.domain.ticket.RestoredTicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource
import com.sza.fastmediasorter.domain.ticket.TicketDeliveryReport
import com.sza.fastmediasorter.domain.ticket.TicketUploadProgress
import com.sza.fastmediasorter.domain.usecase.feedback.AttachFeedbackLogsUseCase
import com.sza.fastmediasorter.domain.usecase.feedback.ObserveFeedbackFoldersUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.FileTicketUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.GetTicketProjectsUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.GrantTicketDriveAccessUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.ObserveTicketDriveAccountUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.ObserveTicketOutboxUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.ResolveTicketDestinationUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketDestinationPickerManager
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/** S4765: when the composer offers the Drive consent action and what each outcome of that screen posts. */
@OptIn(ExperimentalCoroutinesApi::class)
class TicketComposerViewModelTest {

    @get:Rule val mainDispatcherRule = MainDispatcherRule()

    private val outboxRows = MutableStateFlow<List<TicketOutboxEntry>>(emptyList())
    private val uploadProgressFlow = MutableStateFlow<TicketUploadProgress?>(null)
    private val internetAvailableFlow = MutableStateFlow(true)
    private val fileTicket = mockk<FileTicketUseCase>()
    private val getProjects = mockk<GetTicketProjectsUseCase>()
    private val observeOutbox = mockk<ObserveTicketOutboxUseCase>()

    // A spy, not a mock: the call site takes the default scopes, which are read from the policy the use case holds.
    private val grantAccess = spyk(
        GrantTicketDriveAccessUseCase(
            mockk(),
            mockk<GoogleDriveScopePolicy> {
                every { driveConsentGrantScopes } returns setOf(GoogleScope.DRIVE)
                every { signInScopes } returns setOf(GoogleScope.DRIVE)
            },
        ),
    )
    private val attachFeedbackLogs = mockk<AttachFeedbackLogsUseCase>()
    private val observeFolders = mockk<ObserveFeedbackFoldersUseCase>()
    private val networkStateMonitor = mockk<NetworkStateMonitor> {
        every { ensureMonitoring() } just Runs
        every { internetAvailable } returns internetAvailableFlow
    }
    private val prefsEditor = mockk<SharedPreferences.Editor>(relaxed = true)
    private val prefs = mockk<SharedPreferences> {
        every { getString(any(), any()) } returns null
        every { edit() } returns prefsEditor
    }
    private val context = mockk<Context> {
        every { getSharedPreferences(any(), any()) } returns prefs
    }
    private val activity = mockk<Activity>()

    private fun viewModel(
        savedDestination: TicketDestination? = null,
        foldersFlow: Flow<FeedbackFolderChoice> = flowOf(FeedbackFolderChoice()),
        driveAccountFlow: Flow<String?> = flowOf(null),
        driveOffered: Boolean = true,
    ): TicketComposerViewModel {
        coEvery { getProjects(any()) } returns null
        every { observeOutbox() } returns outboxRows
        every { observeOutbox.uploadProgress() } returns uploadProgressFlow
        coEvery { observeOutbox.refresh() } just Runs
        coEvery { observeOutbox.pollInFlight() } just Runs
        coEvery { observeOutbox.deliverQueued() } returns TicketDeliveryReport(delivered = 0, waiting = 0)
        coEvery { observeOutbox.findDuplicate(any()) } returns null
        coEvery { observeOutbox.lastDestination() } returns savedDestination
        coEvery { observeOutbox.saveLastDestination(any()) } just Runs
        every { observeFolders() } returns foldersFlow
        coEvery { observeFolders.refreshDirectStatus() } just Runs
        return TicketComposerViewModel(
            context,
            fileTicket,
            getProjects,
            observeOutbox,
            grantAccess,
            attachFeedbackLogs,
            observeFolders,
            mockk<ObserveTicketDriveAccountUseCase> { every { this@mockk.invoke() } returns driveAccountFlow },
            ResolveTicketDestinationUseCase(
                mockk<GoogleDriveScopePolicy> { every { supportsArbitraryFolderBrowse } returns driveOffered }
            ),
            networkStateMonitor,
            mainDispatcherRule.testDispatcher,
        )
    }

    private fun entry(
        failure: String?,
        destination: TicketDestination = TicketDestination.Drive,
        state: TicketOutboxState = TicketOutboxState.WAITING
    ) = TicketOutboxEntry(
        packetId = "p1",
        createdAtEpochMs = 0L,
        title = "t",
        project = null,
        state = state,
        failure = failure,
        destination = destination
    )

    @Test
    fun `access is offered only while a Drive packet waits for a missing sign-in`() = runTest {
        val viewModel = viewModel()
        advanceUntilIdle()
        assertFalse(viewModel.state.value.driveAccessNeeded)

        outboxRows.value = listOf(entry(TicketOutboxEntry.NOT_SIGNED_IN_FAILURE))
        advanceUntilIdle()
        assertTrue(viewModel.state.value.driveAccessNeeded)

        outboxRows.value = listOf(entry("timeout: socket is not established"))
        advanceUntilIdle()
        assertFalse(viewModel.state.value.driveAccessNeeded)

        outboxRows.value = listOf(entry(TicketOutboxEntry.NOT_SIGNED_IN_FAILURE, TicketDestination.Folder(7L)))
        advanceUntilIdle()
        assertFalse(viewModel.state.value.driveAccessNeeded)

        outboxRows.value = listOf(entry(TicketOutboxEntry.NOT_SIGNED_IN_FAILURE, TicketDestination.ExchangeDirect))
        advanceUntilIdle()
        assertFalse(viewModel.state.value.driveAccessNeeded)

        outboxRows.value = listOf(entry(TicketOutboxEntry.NOT_SIGNED_IN_FAILURE, state = TicketOutboxState.QUEUED))
        advanceUntilIdle()
        assertFalse(viewModel.state.value.driveAccessNeeded)
    }

    @Test
    fun `a grant posts its notice, reloads the project list and asks for a delivery pass`() = runTest {
        val account = PrimaryGoogleAccount("owner@example.com", null, null, setOf(GoogleScope.DRIVE), Instant.EPOCH)
        coEvery { grantAccess(any(), any(), any()) } returns IdentitySignInResult.Success(account)
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.grantDriveAccess(activity)
        advanceUntilIdle()

        assertEquals(TicketComposerNotice.DriveAccessGranted, viewModel.state.value.notice)
        assertFalse(viewModel.state.value.busy)
        coVerify(exactly = 2) { getProjects(TicketDestination.Drive) }
        coVerify(exactly = 2) { observeOutbox.refresh() }
    }

    @Test
    fun `a declined consent screen posts its notice and leaves the queue alone`() = runTest {
        coEvery { grantAccess(any(), any(), any()) } returns IdentitySignInResult.Cancelled
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.grantDriveAccess(activity)
        advanceUntilIdle()

        assertEquals(TicketComposerNotice.DriveAccessDeclined, viewModel.state.value.notice)
        assertFalse(viewModel.state.value.busy)
        coVerify(exactly = 1) { getProjects(TicketDestination.Drive) }
        coVerify(exactly = 1) { observeOutbox.refresh() }
    }

    @Test
    fun `a consent screen that could not be shown posts the failure notice`() = runTest {
        coEvery { grantAccess(any(), any(), any()) } returns
            IdentitySignInResult.Failed(IdentityFailureReason.UnknownError)
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.grantDriveAccess(activity)
        advanceUntilIdle()

        assertEquals(TicketComposerNotice.DriveAccessFailed, viewModel.state.value.notice)
        assertFalse(viewModel.state.value.busy)
    }

    @Test
    fun `attaching logs appends the diagnostic archive attachment`() = runTest {
        val archive = TicketAttachmentSource(
            uri = "content://com.sza.fastmediasorter.fileprovider/cache/FastMediaSorter-logs-1.zip",
            displayName = "FastMediaSorter-logs-1.zip",
            mimeType = "application/zip",
            role = TicketAttachmentRole.LOG
        )
        coEvery { attachFeedbackLogs() } returns archive
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.attachLogs()
        advanceUntilIdle()

        assertEquals(listOf(archive), viewModel.state.value.attachments)
        assertEquals(archive.uri, viewModel.state.value.logArchiveUri)
        assertFalse(viewModel.state.value.buildingLogs)
        assertEquals(null, viewModel.state.value.notice)
    }

    @Test
    fun `attaching logs twice replaces the previous generated archive and keeps other attachments`() = runTest {
        val screenshot = TicketAttachmentSource(
            uri = "content://media/screenshot.png",
            displayName = "screenshot.png",
            mimeType = "image/png",
            role = TicketAttachmentRole.SCREENSHOT
        )
        val firstArchive = TicketAttachmentSource(
            uri = "content://com.sza.fastmediasorter.fileprovider/cache/FastMediaSorter-logs-1.zip",
            displayName = "FastMediaSorter-logs-1.zip",
            mimeType = "application/zip",
            role = TicketAttachmentRole.LOG
        )
        val secondArchive = TicketAttachmentSource(
            uri = "content://com.sza.fastmediasorter.fileprovider/cache/FastMediaSorter-logs-2.zip",
            displayName = "FastMediaSorter-logs-2.zip",
            mimeType = "application/zip",
            role = TicketAttachmentRole.LOG
        )
        coEvery { attachFeedbackLogs() } returnsMany listOf(firstArchive, secondArchive)
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.addAttachments(listOf(screenshot))
        viewModel.attachLogs()
        advanceUntilIdle()
        viewModel.attachLogs()
        advanceUntilIdle()

        assertEquals(listOf(screenshot, secondArchive), viewModel.state.value.attachments)
        assertEquals(secondArchive.uri, viewModel.state.value.logArchiveUri)
    }

    @Test
    fun `attaching logs with no exportable files posts the no-logs notice`() = runTest {
        coEvery { attachFeedbackLogs() } returns null
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.attachLogs()
        advanceUntilIdle()

        assertEquals(TicketComposerNotice.NoLogs, viewModel.state.value.notice)
        assertTrue(viewModel.state.value.attachments.isEmpty())
        assertFalse(viewModel.state.value.buildingLogs)
    }

    @Test
    fun `a diagnostic archive build failure posts the logs-failed notice`() = runTest {
        coEvery { attachFeedbackLogs() } throws AttachFeedbackLogsUseCase.ArchiveBuildFailed()
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.attachLogs()
        advanceUntilIdle()

        assertEquals(TicketComposerNotice.LogsFailed, viewModel.state.value.notice)
        assertTrue(viewModel.state.value.attachments.isEmpty())
        assertFalse(viewModel.state.value.buildingLogs)
    }

    @Test
    fun `resend posts Resent on success and ResendFailed on failure`() = runTest {
        coEvery { observeOutbox.resend("p1") } returns Result.success("p2")
        coEvery { observeOutbox.resend("bad") } returns Result.failure(IllegalStateException("missing"))
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.resend("p1")
        advanceUntilIdle()
        assertEquals(TicketComposerNotice.Resent, viewModel.state.value.notice)
        assertFalse(viewModel.state.value.busy)

        viewModel.resend("bad")
        advanceUntilIdle()
        assertEquals(TicketComposerNotice.ResendFailed("missing"), viewModel.state.value.notice)
        assertFalse(viewModel.state.value.busy)
    }

    @Test
    fun `restore loads text project destination and attachments into state`() = runTest {
        val shot = TicketAttachmentSource("file:///tmp/a.png", "a.png", "image/png", TicketAttachmentRole.SCREENSHOT)
        coEvery { observeOutbox.restore("p1") } returns Result.success(
            RestoredTicketDraft(
                packetId = "p1",
                text = "Restored body",
                project = "fms-a",
                destination = TicketDestination.Folder(42L),
                attachments = listOf(shot)
            )
        )
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.restore("p1")
        advanceUntilIdle()

        assertEquals(TicketComposerNotice.Restored, viewModel.state.value.notice)
        assertEquals(listOf(shot), viewModel.state.value.attachments)
        assertEquals(TicketDestination.Folder(42L), viewModel.state.value.destination)
        assertEquals("Restored body", viewModel.state.value.restoredForm?.text)
        assertEquals("fms-a", viewModel.state.value.restoredForm?.project)
        assertFalse(viewModel.state.value.busy)
    }

    @Test
    fun `choosing ExchangeDirect reloads projects for that destination`() = runTest {
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.chooseDestination(TicketDestination.ExchangeDirect)
        advanceUntilIdle()

        assertEquals(TicketDestination.ExchangeDirect, viewModel.state.value.destination)
        coVerify(exactly = 1) { getProjects(TicketDestination.ExchangeDirect) }
    }

    @Test
    fun `restore failure posts RestoreFailed notice`() = runTest {
        coEvery { observeOutbox.restore("p1") } returns Result.failure(IllegalStateException("gone"))
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.restore("p1")
        advanceUntilIdle()

        assertEquals(TicketComposerNotice.RestoreFailed("gone"), viewModel.state.value.notice)
        assertFalse(viewModel.state.value.busy)
    }

    @Test
    fun `sending with blank text and an audio attachment stages the draft without requiring text`() = runTest {
        val voice = TicketAttachmentSource(
            uri = "file:///cache/voice-note-1.m4a",
            displayName = "voice-note-1.m4a",
            mimeType = "audio/mp4",
            role = TicketAttachmentRole.VOICE
        )
        coEvery { fileTicket(any()) } returns Result.success("packet-voice-1")
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.addAttachments(listOf(voice))
        viewModel.send("   ", 0)
        advanceUntilIdle()

        assertEquals(TicketComposerNotice.Queued, viewModel.state.value.notice)
        assertTrue(viewModel.state.value.attachments.isEmpty())
        assertEquals(1, viewModel.state.value.sentCount)
        assertFalse(viewModel.state.value.busy)
        coVerify(exactly = 1) {
            fileTicket(
                match { draft ->
                    draft.text.isBlank() && draft.attachments == listOf(voice)
                }
            )
        }
    }

    @Test
    fun `sending with blank text and no attachments posts EmptyDraft`() = runTest {
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.send("   ", 0)
        advanceUntilIdle()

        assertEquals(TicketComposerNotice.EmptyDraft, viewModel.state.value.notice)
        assertEquals(0, viewModel.state.value.sentCount)
        coVerify(exactly = 0) { fileTicket(any()) }
    }

    @Test
    fun `sending a draft over the size limit posts PacketTooLarge and preserves attachments`() = runTest {
        val huge = TicketAttachmentSource(
            uri = "content://provider/huge.mp4",
            displayName = "huge.mp4",
            mimeType = "video/mp4",
            role = TicketAttachmentRole.OTHER,
            sizeBytes = OVER_LIMIT_BYTES
        )
        coEvery { fileTicket(any()) } returns Result.failure(TicketPacketLimitException.TooLarge(OVER_LIMIT_BYTES))
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.addAttachments(listOf(huge))
        viewModel.send("Too large", 0)
        advanceUntilIdle()

        assertEquals(
            TicketComposerNotice.PacketTooLarge(MAX_MIB, EXPECTED_EXCESS_MIB),
            viewModel.state.value.notice
        )
        assertEquals(listOf(huge), viewModel.state.value.attachments)
        assertEquals(0, viewModel.state.value.sentCount)
        assertFalse(viewModel.state.value.busy)
    }

    @Test
    fun `sending a draft with too many files posts TooManyFiles and preserves attachments`() = runTest {
        val file = TicketAttachmentSource("content://a", "a.png", "image/png", TicketAttachmentRole.SCREENSHOT)
        val count = TicketPacketManifest.MAX_FILES + EXTRA_FILES
        coEvery { fileTicket(any()) } returns Result.failure(TicketPacketLimitException.TooManyFiles(count))
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.addAttachments(listOf(file))
        viewModel.send("Too many", 0)
        advanceUntilIdle()

        assertEquals(
            TicketComposerNotice.TooManyFiles(TicketPacketManifest.MAX_FILES, EXTRA_FILES),
            viewModel.state.value.notice
        )
        assertEquals(listOf(file), viewModel.state.value.attachments)
        assertEquals(0, viewModel.state.value.sentCount)
        assertFalse(viewModel.state.value.busy)
    }

    @Test
    fun `persisted ExchangeDirect destination is restored on open even when receiver is unavailable`() = runTest {
        val folders = flowOf(
            FeedbackFolderChoice(
                available = false,
                directAvailable = false,
                directStatus = TicketDirectChannelStatus.NoReceiver,
            )
        )
        val viewModel = viewModel(
            savedDestination = TicketDestination.ExchangeDirect,
            foldersFlow = folders,
            driveAccountFlow = flowOf("owner@example.com"),
        )
        advanceUntilIdle()

        assertEquals(TicketDestination.ExchangeDirect, viewModel.state.value.destination)
        coVerify(exactly = 1) { getProjects(TicketDestination.ExchangeDirect) }
    }

    @Test
    fun `with no saved destination and no Drive account ExchangeDirect is preselected when ready`() = runTest {
        val folders = flowOf(
            FeedbackFolderChoice(
                available = true,
                folders = listOf(FeedbackFolder(1L, "NAS", viaExchange = false)),
                directAvailable = true,
                directStatus = TicketDirectChannelStatus.Ready(listOf("SZAMEDIA")),
            )
        )
        val viewModel = viewModel(
            savedDestination = null,
            foldersFlow = folders,
            driveAccountFlow = flowOf(null),
        )
        advanceUntilIdle()

        assertEquals(TicketDestination.ExchangeDirect, viewModel.state.value.destination)
        coVerify(exactly = 1) { getProjects(TicketDestination.ExchangeDirect) }
    }

    @Test
    fun `without the Drive route the form opens on the computer and offers no Drive access`() = runTest {
        outboxRows.value = listOf(entry(TicketOutboxEntry.NOT_SIGNED_IN_FAILURE))
        val viewModel = viewModel(
            savedDestination = TicketDestination.Drive,
            driveAccountFlow = flowOf("owner@example.com"),
            driveOffered = false,
        )
        assertEquals(TicketDestination.ExchangeDirect, viewModel.state.value.destination)
        advanceUntilIdle()

        assertFalse(viewModel.driveOffered)
        assertEquals(TicketDestination.ExchangeDirect, viewModel.state.value.destination)
        assertFalse(viewModel.state.value.driveAccessNeeded)
        coVerify(exactly = 0) { getProjects(TicketDestination.Drive) }
    }

    @Test
    fun `without the Drive route a restored Drive ticket is addressed to the computer`() = runTest {
        coEvery { observeOutbox.restore("p1") } returns Result.success(
            RestoredTicketDraft("p1", "Old body", null, TicketDestination.Drive, emptyList())
        )
        val viewModel = viewModel(driveOffered = false)
        advanceUntilIdle()

        viewModel.restore("p1")
        advanceUntilIdle()

        assertEquals("Old body", viewModel.state.value.restoredForm?.text)
        assertEquals(TicketDestination.ExchangeDirect, viewModel.state.value.destination)
    }

    @Test
    fun `choosing a destination and sending a ticket persist the destination`() = runTest {
        coEvery { fileTicket(any()) } returns Result.success("pkt-1")
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.chooseDestination(TicketDestination.ExchangeDirect)
        advanceUntilIdle()
        viewModel.send("Test body", 0)
        advanceUntilIdle()

        coVerify(exactly = 2) { observeOutbox.saveLastDestination(TicketDestination.ExchangeDirect) }
    }

    @Test
    fun `temporary connection loss while open does not switch ExchangeDirect back to Drive`() = runTest {
        val foldersFlow = MutableStateFlow(
            FeedbackFolderChoice(
                available = true,
                directAvailable = true,
                directStatus = TicketDirectChannelStatus.Ready(listOf("SZAMEDIA")),
            )
        )
        val viewModel = viewModel(
            savedDestination = TicketDestination.ExchangeDirect,
            foldersFlow = foldersFlow,
        )
        advanceUntilIdle()
        assertEquals(TicketDestination.ExchangeDirect, viewModel.state.value.destination)

        foldersFlow.value = FeedbackFolderChoice(
            available = false,
            directAvailable = false,
            directStatus = TicketDirectChannelStatus.Unreachable,
        )
        advanceUntilIdle()

        assertEquals(TicketDestination.ExchangeDirect, viewModel.state.value.destination)
    }

    @Test
    fun `duplicate send prompts first and stages only after confirmDuplicateSend`() = runTest {
        val existing = entry(failure = null, state = TicketOutboxState.PROCESSED)
        coEvery { fileTicket(any()) } returns Result.success("pkt-dup-override")
        val viewModel = viewModel()
        // viewModel() stubs findDuplicate to null and MockK answers with the last stub, so this one goes after it.
        coEvery { observeOutbox.findDuplicate(any()) } returns existing
        advanceUntilIdle()

        viewModel.send("Same ticket", 0)
        advanceUntilIdle()

        assertEquals(existing, viewModel.state.value.duplicatePrompt?.existing)
        assertEquals(0, viewModel.state.value.sentCount)
        coVerify(exactly = 0) { fileTicket(any()) }

        viewModel.confirmDuplicateSend()
        advanceUntilIdle()

        assertEquals(null, viewModel.state.value.duplicatePrompt)
        assertEquals(1, viewModel.state.value.sentCount)
        coVerify(exactly = 1) { fileTicket(any()) }
    }

    @Test
    fun `pollActiveOutbox triggers pollInFlight for sent rows while open`() = runTest {
        val viewModel = viewModel()
        advanceUntilIdle()
        outboxRows.value = listOf(entry(failure = null, state = TicketOutboxState.SENT))

        val pollJob = launch {
            viewModel.pollActiveOutbox(
                verdictIntervalMs = TEST_POLL_MS,
                waitingIntervalMs = TEST_POLL_MS,
                queuedIntervalMs = TEST_POLL_MS,
            )
        }
        advanceTimeBy(TEST_POLL_MS + 1L)
        pollJob.cancel()

        coVerify(atLeast = 1) { observeOutbox.pollInFlight() }
    }

    @Test
    fun `send triggers immediate deliverQueued after staging succeeds`() = runTest {
        coEvery { fileTicket(any()) } returns Result.success("pkt-now")
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.send("Urgent note", 0)
        advanceUntilIdle()

        coVerify(exactly = 1) { observeOutbox.deliverQueued() }
    }

    @Test
    fun `networkAvailable mirrors NetworkStateMonitor internetAvailable flow`() = runTest {
        val viewModel = viewModel()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.networkAvailable)

        internetAvailableFlow.value = false
        advanceUntilIdle()
        assertFalse(viewModel.state.value.networkAvailable)

        outboxRows.value = listOf(entry(failure = null, state = TicketOutboxState.QUEUED))
        internetAvailableFlow.value = true
        advanceUntilIdle()
        assertTrue(viewModel.state.value.networkAvailable)
        coVerify(exactly = 1) { observeOutbox.deliverQueued() }
    }

    @Test
    fun `receiver appearing while form is open clears direct warning and polls directory`() = runTest {
        val foldersFlow = MutableStateFlow(
            FeedbackFolderChoice(
                available = false,
                directAvailable = false,
                directStatus = TicketDirectChannelStatus.NoReceiver,
            )
        )
        val viewModel = viewModel(
            savedDestination = TicketDestination.ExchangeDirect,
            foldersFlow = foldersFlow,
        )
        val collectJob = backgroundScope.launch { viewModel.folders.collect {} }
        advanceUntilIdle()

        assertEquals(
            R.string.ticket_inbox_direct_reason_no_receiver,
            TicketDestinationPickerManager.directStatusMessageRes(
                viewModel.folders.value.directStatus,
                viewModel.state.value.destination,
            ),
        )

        // The poll never returns while an account is configured; in the foreground advanceUntilIdle never ends.
        val pollJob = backgroundScope.launch { viewModel.pollDirectChannel(intervalMs = TEST_POLL_MS) }
        advanceTimeBy(TEST_POLL_MS + 1L)
        coVerify(atLeast = 1) { observeFolders.refreshDirectStatus() }

        foldersFlow.value = FeedbackFolderChoice(
            available = true,
            directAvailable = true,
            directStatus = TicketDirectChannelStatus.Ready(listOf("SZAMEDIA")),
        )
        advanceUntilIdle()

        assertNull(
            TicketDestinationPickerManager.directStatusMessageRes(
                viewModel.folders.value.directStatus,
                viewModel.state.value.destination,
            ),
        )
        coVerify(exactly = 2) { getProjects(TicketDestination.ExchangeDirect) }
        pollJob.cancel()
        collectJob.cancel()
    }

    @Test
    fun `actionable form refusal persists in formError until user removes attachment or edits text`() = runTest {
        val huge = TicketAttachmentSource(
            uri = "content://provider/huge.mp4",
            displayName = "huge.mp4",
            mimeType = "video/mp4",
            role = TicketAttachmentRole.OTHER,
            sizeBytes = OVER_LIMIT_BYTES,
        )
        coEvery { fileTicket(any()) } returns Result.failure(TicketPacketLimitException.TooLarge(OVER_LIMIT_BYTES))
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.addAttachments(listOf(huge))
        viewModel.send("Too large", 0)
        advanceUntilIdle()
        viewModel.consumeNotice()

        assertEquals(
            TicketComposerNotice.PacketTooLarge(MAX_MIB, EXPECTED_EXCESS_MIB),
            viewModel.state.value.formError,
        )

        viewModel.removeAttachment(huge.uri)
        assertNull(viewModel.state.value.formError)

        viewModel.send("   ", 0)
        assertEquals(TicketComposerNotice.EmptyDraft, viewModel.state.value.formError)

        viewModel.onDraftTextChanged()
        assertNull(viewModel.state.value.formError)
    }

    private companion object {
        const val BYTES_PER_MIB = 1024L * 1024L
        const val MAX_MIB = 200
        const val OVER_LIMIT_BYTES = 205L * BYTES_PER_MIB
        const val EXPECTED_EXCESS_MIB = 5
        const val EXTRA_FILES = 3
        const val TEST_POLL_MS = 100L
    }
}
