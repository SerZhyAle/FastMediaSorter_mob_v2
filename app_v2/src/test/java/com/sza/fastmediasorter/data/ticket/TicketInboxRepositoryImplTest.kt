package com.sza.fastmediasorter.data.ticket

import android.content.Context
import android.util.Log
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.data.transfer.DirectoryTreeTransferManager
import com.sza.fastmediasorter.data.transfer.FileOperationStrategy
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketDirectFailureCodes
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketCodec
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketFile
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketManifest
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketRefusal
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketResult
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.TicketChannelPutOutcome
import com.sza.fastmediasorter.domain.repository.TicketChannelRemote
import com.sza.fastmediasorter.domain.repository.TicketChannelResultOutcome
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import com.sza.fastmediasorter.domain.usecase.ticket.DeliverQueuedTicketsUseCase
import com.sza.fastmediasorter.worker.TicketInboxDeliveryWorker
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * S4806: unit tests for [TicketInboxRepositoryImpl] routing across Drive, Folder and ExchangeDirect,
 * the `QUEUED -> SENT -> RECEIVED -> PROCESSED` / `FAILED` state walk, failure retention and mutex lock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TicketInboxRepositoryImplTest {

    @get:Rule
    val temp = TemporaryFolder()

    // A staged packet schedules delivery through WorkManager, which a plain JVM test never initializes.
    @Before
    fun stubDeliveryWorker() {
        mockkObject(TicketInboxDeliveryWorker.Companion)
        every { TicketInboxDeliveryWorker.enqueue(any()) } just runs
    }

    @After
    fun releaseDeliveryWorker() {
        unmockkObject(TicketInboxDeliveryWorker.Companion)
    }

    private val context = mockk<Context>(relaxed = true)
    private val store = mockk<TicketOutboxStore>()
    private val driveInbox = mockk<GoogleDriveTicketInboxDataSource> { every { isReachable } returns true }
    private val folderInbox = mockk<ResourceTicketInboxDataSource>()

    private fun staged(
        packetId: String,
        destination: TicketDestination,
        state: TicketOutboxState = TicketOutboxState.QUEUED,
    ): StagedTicketPacket {
        val dir = temp.newFolder(packetId)
        val manifest = TicketPacketManifest(
            packetId = packetId,
            createdAtEpochMs = CREATED_AT_MS,
            senderDeviceName = "Phone",
            senderDeviceId = "phone-1",
            targetDeviceName = null,
            files = emptyList<TicketPacketFile>(),
            project = null,
            text = "body",
        )
        File(dir, TicketPacketManifest.MANIFEST_FILE_NAME)
            .writeText(TicketPacketCodec.manifestToJson(manifest), Charsets.UTF_8)
        val entry = TicketOutboxEntry(
            packetId = packetId,
            createdAtEpochMs = CREATED_AT_MS,
            title = "body",
            project = null,
            state = state,
            destination = destination,
            origin = TicketOrigin.TICKET,
        )
        return StagedTicketPacket(dir, manifest, entry)
    }

    private fun fakeRemote(
        currentAccount: () -> String? = { ACCOUNT_A },
        onPut: suspend (File, ByteArray, String?) -> TicketChannelPutOutcome = { _, _, _ ->
            TicketChannelPutOutcome.Stored("2026-12-05T10:00:00Z")
        },
        onResult: suspend (String, String?) -> TicketChannelResultOutcome = { _, _ ->
            TicketChannelResultOutcome.NotFound
        },
        onProjects: suspend () -> List<TicketProject>? = { null },
    ): TicketChannelRemote = object : TicketChannelRemote {
        override val available: Flow<Boolean> = MutableStateFlow(true)
        override suspend fun currentAccountIdentity(): String? = currentAccount()
        override suspend fun put(
            packetFolder: File,
            manifestBytes: ByteArray,
            accountIdentity: String?,
            onProgress: ((Long, Long) -> Unit)?,
        ): TicketChannelPutOutcome = onPut(packetFolder, manifestBytes, accountIdentity)
        override suspend fun readResult(
            packetId: String,
            accountIdentity: String?,
        ): TicketChannelResultOutcome = onResult(packetId, accountIdentity)
        override suspend fun readProjects(): List<TicketProject>? = onProjects()
    }

    private fun repo(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        remote: TicketChannelRemote,
        inbox: GoogleDriveTicketInboxDataSource = driveInbox,
    ) = TicketInboxRepositoryImpl(
        context = context,
        store = store,
        inbox = inbox,
        folderInbox = folderInbox,
        exchangeInbox = ExchangeTicketInboxDataSource(remote),
        io = dispatcher,
    )

    @Test
    fun `ExchangeDirect packet uploads through exchange source without asking Drive sign-in`() = runTest {
        val packet = staged("pkt-direct", TicketDestination.ExchangeDirect)
        var putCalls = 0
        val updated = slot<TicketOutboxEntry>()
        every { store.list() } returns listOf(packet)
        every { store.update(packet, capture(updated)) } answers { Unit }

        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(onPut = { _, _, _ ->
                putCalls++
                TicketChannelPutOutcome.Stored("2026-12-05T10:00:00Z")
            }),
        )

        val report = repository.deliverQueued()

        assertEquals(1, report.delivered)
        assertEquals(0, report.waiting)
        assertEquals(1, putCalls)
        assertEquals(TicketOutboxState.SENT, updated.captured.state)
        assertNull(updated.captured.failure)
        coVerify(exactly = 0) { driveInbox.ensureSignedIn() }
        coVerify(exactly = 0) { driveInbox.upload(any(), any()) }
        coVerify(exactly = 0) { folderInbox.upload(any(), any(), any()) }
    }

    @Test
    fun `Drive and Folder packets deliver through their own sources unchanged`() = runTest {
        val drivePacket = staged("pkt-drive", TicketDestination.Drive)
        val folderPacket = staged("pkt-folder", TicketDestination.Folder(FOLDER_ID))
        every { store.list() } returns listOf(drivePacket, folderPacket)
        every { store.update(any(), any()) } answers { Unit }
        coEvery { driveInbox.ensureSignedIn() } returns true
        coEvery { driveInbox.upload(drivePacket.folder, drivePacket.manifest) } answers { Unit }
        coEvery { folderInbox.upload(FOLDER_ID, folderPacket.folder, folderPacket.manifest) } answers { Unit }

        val repository = repo(StandardTestDispatcher(testScheduler), fakeRemote())
        val report = repository.deliverQueued()

        assertEquals(2, report.delivered)
        coVerify(exactly = 1) { driveInbox.upload(drivePacket.folder, drivePacket.manifest) }
        coVerify(exactly = 1) { folderInbox.upload(FOLDER_ID, folderPacket.folder, folderPacket.manifest) }
    }

    @Test
    fun `state walk follows SENT to RECEIVED to PROCESSED`() = runTest {
        var current = staged("pkt-walk", TicketDestination.ExchangeDirect, state = TicketOutboxState.SENT)
        every { store.list() } answers { listOf(current) }
        every { store.update(any(), any()) } answers {
            val next = secondArg<TicketOutboxEntry>()
            current = current.copy(entry = next)
        }
        var stageIndex = 0
        val outcomes = listOf(
            TicketChannelResultOutcome.Received,
            TicketChannelResultOutcome.Answered(TicketPacketResult(listOf("S4806"), "filed")),
        )
        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(onResult = { _, _ -> outcomes[stageIndex++] }),
        )

        repository.syncStatuses()
        assertEquals(TicketOutboxState.RECEIVED, current.entry.state)

        repository.syncStatuses()
        assertEquals(TicketOutboxState.PROCESSED, current.entry.state)
        assertEquals(listOf("S4806"), current.entry.tickets)
    }

    @Test
    fun `PacketExpired verdict transitions SENT to FAILED with refusal line`() = runTest {
        var current = staged("pkt-expired", TicketDestination.ExchangeDirect, state = TicketOutboxState.SENT)
        every { store.list() } answers { listOf(current) }
        every { store.update(any(), any()) } answers {
            current = current.copy(entry = secondArg())
        }
        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(
                onResult = { _, _ ->
                    TicketChannelResultOutcome.Refused(TicketPacketRefusal("PacketExpired", "Lifetime ended"))
                },
            ),
        )

        repository.syncStatuses()

        assertEquals(TicketOutboxState.FAILED, current.entry.state)
        assertEquals("PacketExpired: Lifetime ended", current.entry.failure)
    }

    @Test
    fun `unavailable direct channel keeps entry waiting with typed reason and same destination`() = runTest {
        val packet = staged("pkt-wait", TicketDestination.ExchangeDirect)
        val updated = slot<TicketOutboxEntry>()
        every { store.list() } returns listOf(packet)
        every { store.update(packet, capture(updated)) } answers { Unit }

        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(onPut = { _, _, _ -> TicketChannelPutOutcome.NoReceiver }),
        )

        val report = repository.deliverQueued()

        assertEquals(0, report.delivered)
        assertEquals(1, report.waiting)
        assertEquals(0, report.blocked)
        assertEquals(TicketOutboxState.WAITING, updated.captured.state)
        assertEquals(TicketDestination.ExchangeDirect, updated.captured.destination)
        assertEquals(TicketDirectFailureCodes.NO_RECEIVER, updated.captured.failure)
    }

    @Test
    fun `concurrent deliverQueued passes upload packet once under mutex`() = runTest {
        var current = staged("pkt-mutex", TicketDestination.ExchangeDirect)
        var uploads = 0
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        every { store.list() } answers { listOf(current) }
        every { store.update(any(), any()) } answers {
            current = current.copy(entry = secondArg())
        }
        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(onPut = { _, _, _ ->
                uploads++
                firstEntered.complete(Unit)
                releaseFirst.await()
                TicketChannelPutOutcome.Stored("2026-12-05T10:00:00Z")
            }),
        )

        val first = async { repository.deliverQueued() }
        firstEntered.await()
        val second = async { repository.deliverQueued() }
        releaseFirst.complete(Unit)

        assertEquals(1, first.await().delivered)
        assertEquals(0, second.await().delivered)
        assertEquals(1, uploads)
    }

    @Test
    fun `loadProjects reads from exchange source for ExchangeDirect and returns null for Folder`() = runTest {
        val list = listOf(TicketProject("fms-a", "FMS Android"))
        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(onProjects = { list }),
        )

        assertEquals(list, repository.loadProjects(TicketDestination.ExchangeDirect))
        assertNull(repository.loadProjects(TicketDestination.Folder(FOLDER_ID)))
    }

    @Test
    fun `syncStatuses skips remaining packets on unreachable folder while polling exchange`() = runTest {
        val folderA = staged("pkt-f1", TicketDestination.Folder(FOLDER_ID), state = TicketOutboxState.SENT)
        val folderB = staged("pkt-f2", TicketDestination.Folder(FOLDER_ID), state = TicketOutboxState.SENT)
        var direct = staged("pkt-ex", TicketDestination.ExchangeDirect, state = TicketOutboxState.SENT)
        every { store.list() } answers { listOf(folderA, folderB, direct) }
        every { store.update(any(), any()) } answers {
            val next = secondArg<TicketOutboxEntry>()
            if (next.packetId == direct.entry.packetId) direct = direct.copy(entry = next)
        }
        coEvery { folderInbox.readVerdict(FOLDER_ID, any()) } throws
            IOException("timeout", SocketTimeoutException("socket is not established"))

        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(onResult = { _, _ -> TicketChannelResultOutcome.Received }),
        )
        val outcome = repository.syncStatuses()

        assertTrue(outcome.isFailure)
        assertEquals(TicketOutboxState.RECEIVED, direct.entry.state)
        coVerify(exactly = 1) { folderInbox.readVerdict(FOLDER_ID, any()) }
    }

    @Test
    fun `ResourceTicketInboxDataSource readVerdict propagates exists transport failure`() = runTest {
        val resource = mockk<MediaResource> {
            every { path } returns "sftp://192.168.1.100:61423/ticket-inbox"
            every { isReadOnly } returns false
            every { name } returns "Inbox"
        }
        val resources = mockk<ResourceRepository> {
            coEvery { getResourceById(FOLDER_ID) } returns resource
        }
        val strategy = mockk<FileOperationStrategy> {
            coEvery { exists(any()) } returns
                Result.failure(IOException("timeout", SocketTimeoutException("socket is not established")))
        }
        val dataSource = ResourceTicketInboxDataSource(
            resources = resources,
            transfer = mockk<DirectoryTreeTransferManager>(relaxed = true),
            strategies = mapOf("sftp" to strategy),
        )

        val thrown = runCatching { dataSource.readVerdict(FOLDER_ID, "pkt-1") }.exceptionOrNull()

        assertTrue(thrown is IOException)
        coVerify(exactly = 1) { strategy.exists(any()) }
    }

    @Test
    fun `syncStatuses suppresses repeated signed-out Drive warnings until sign-in succeeds`() = runTest {
        val drivePacket = staged("pkt-drive", TicketDestination.Drive, state = TicketOutboxState.SENT)
        every { store.list() } returns listOf(drivePacket)
        coEvery { driveInbox.ensureSignedIn() } returnsMany listOf(false, false, true, false)
        coEvery { driveInbox.readVerdict("pkt-drive") } returns TicketInboxVerdict.Pending
        val warnings = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (priority >= Log.WARN) warnings.add(message)
            }
        }
        val repository = repo(StandardTestDispatcher(testScheduler), fakeRemote())

        Timber.plant(tree)
        try {
            assertTrue(repository.syncStatuses().isFailure)
            assertTrue(repository.syncStatuses().isFailure)
            assertEquals(1, warnings.size)

            assertTrue(repository.syncStatuses().isSuccess)
            assertTrue(repository.syncStatuses().isFailure)
            assertEquals(2, warnings.size)
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `NotFound verdict transitions direct packet to FAILED with PacketNotFound while Unavailable stays SENT`() =
        runTest {
            var current = staged("pkt-missing", TicketDestination.ExchangeDirect, state = TicketOutboxState.SENT)
            every { store.list() } answers { listOf(current) }
            every { store.update(any(), any()) } answers {
                current = current.copy(entry = secondArg())
            }
            var outcome: TicketChannelResultOutcome = TicketChannelResultOutcome.Unavailable
            val repository = repo(
                StandardTestDispatcher(testScheduler),
                fakeRemote(onResult = { _, _ -> outcome }),
            )

            repository.syncStatuses()
            assertEquals(TicketOutboxState.SENT, current.entry.state)

            outcome = TicketChannelResultOutcome.NotFound
            repository.syncStatuses()
            assertEquals(TicketOutboxState.FAILED, current.entry.state)
            assertEquals(TicketDirectFailureCodes.PACKET_NOT_FOUND, current.entry.failure)
        }

    @Test
    fun `direct packet binds current account on stage and keeps polling that account after outgoing switch`() =
        runTest {
            var activeAccount = ACCOUNT_A
            val stagedPacket = staged("pkt-bound", TicketDestination.ExchangeDirect, state = TicketOutboxState.QUEUED)
                .let { it.copy(entry = it.entry.copy(exchangeAccountIdentity = ACCOUNT_A)) }
            var current = stagedPacket
            val capturedDraft = slot<TicketDraft>()
            val usedAccounts = mutableListOf<String?>()
            coEvery { store.stage(capture(capturedDraft)) } returns stagedPacket
            every { store.list() } answers { listOf(current) }
            every { store.update(any(), any()) } answers {
                current = current.copy(entry = secondArg())
            }

            val repository = repo(
                StandardTestDispatcher(testScheduler),
                fakeRemote(
                    currentAccount = { activeAccount },
                    onPut = { _, _, account ->
                        usedAccounts.add("put:$account")
                        TicketChannelPutOutcome.Stored("2026-12-05T10:00:00Z")
                    },
                    onResult = { _, account ->
                        usedAccounts.add("read:$account")
                        TicketChannelResultOutcome.Received
                    },
                ),
            )

            val staged = repository.stage(
                TicketDraft(
                    text = "body",
                    project = null,
                    attachments = emptyList(),
                    destination = TicketDestination.ExchangeDirect,
                    origin = TicketOrigin.TICKET,
                )
            )
            assertTrue(staged.isSuccess)
            assertEquals(ACCOUNT_A, capturedDraft.captured.exchangeAccountIdentity)

            activeAccount = ACCOUNT_B
            val deliveryReport = repository.deliverQueued()
            assertEquals(1, deliveryReport.delivered)
            assertEquals(1, deliveryReport.awaitingVerdict)

            val verdictReport = DeliverQueuedTicketsUseCase(repository)()
            assertEquals(1, verdictReport.awaitingVerdict)
            assertEquals(listOf("put:$ACCOUNT_A", "read:$ACCOUNT_A"), usedAccounts)
        }

    @Test
    fun `stage and deliverQueued finish while syncStatuses is suspended mid-round`() = runTest {
        val sentPacket = staged("pkt-old", TicketDestination.ExchangeDirect, state = TicketOutboxState.SENT)
        val newPacket = staged("pkt-new", TicketDestination.ExchangeDirect, state = TicketOutboxState.QUEUED)
        val packets = mutableListOf(sentPacket)
        val syncEntered = CompletableDeferred<Unit>()
        val releaseSync = CompletableDeferred<Unit>()
        every { store.list() } answers { packets.toList() }
        every { store.findMatchingActive(any()) } returns null
        coEvery { store.stage(any()) } answers {
            packets.add(newPacket)
            newPacket
        }
        every { store.update(any(), any()) } answers {
            val next = secondArg<TicketOutboxEntry>()
            val index = packets.indexOfFirst { it.entry.packetId == next.packetId }
            if (index >= 0) packets[index] = packets[index].copy(entry = next)
        }
        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(
                onPut = { _, _, _ -> TicketChannelPutOutcome.Stored("2026-12-13T23:00:00Z") },
                onResult = { _, _ ->
                    syncEntered.complete(Unit)
                    releaseSync.await()
                    TicketChannelResultOutcome.Received
                },
            ),
        )

        val syncJob = async { repository.syncStatuses() }
        syncEntered.await()

        val draft = TicketDraft(
            text = "new note",
            project = null,
            attachments = emptyList(),
            destination = TicketDestination.ExchangeDirect,
            origin = TicketOrigin.TICKET,
        )
        assertNull(repository.findDuplicate(draft))
        assertEquals(Result.success("pkt-new"), repository.stage(draft))
        val delivery = repository.deliverQueued()
        assertEquals(1, delivery.delivered)
        assertEquals(TicketOutboxState.SENT, packets.first { it.entry.packetId == "pkt-new" }.entry.state)
        assertTrue(syncJob.isActive)

        releaseSync.complete(Unit)
        val syncOutcome = syncJob.await()
        assertTrue(syncOutcome.isSuccess)
        assertEquals(TicketOutboxState.RECEIVED, packets.first { it.entry.packetId == "pkt-old" }.entry.state)
    }

    @Test
    fun `deliverQueued short-circuits remaining Drive packets on unreachable host while keeping other destinations`() =
        runTest {
            val driveA = staged("pkt-d1", TicketDestination.Drive)
            val driveB = staged("pkt-d2", TicketDestination.Drive)
            val direct = staged("pkt-ex", TicketDestination.ExchangeDirect)
            val updated = mutableMapOf<String, TicketOutboxEntry>()
            every { store.list() } returns listOf(driveA, driveB, direct)
            every { store.update(any(), any()) } answers {
                val next = secondArg<TicketOutboxEntry>()
                updated[next.packetId] = next
            }
            coEvery { driveInbox.ensureSignedIn() } returns true
            val offline = IOException(
                "Unable to resolve host www.googleapis.com",
                UnknownHostException("www.googleapis.com"),
            )
            coEvery { driveInbox.upload(any(), any()) } throws offline

            val repository = repo(StandardTestDispatcher(testScheduler), fakeRemote())
            val report = repository.deliverQueued()

            assertEquals(1, report.delivered)
            assertEquals(2, report.waiting)
            assertEquals(TicketOutboxState.WAITING, updated["pkt-d1"]?.state)
            assertEquals(TicketOutboxState.WAITING, updated["pkt-d2"]?.state)
            assertEquals(offline.message, updated["pkt-d1"]?.failure)
            assertEquals(offline.message, updated["pkt-d2"]?.failure)
            assertEquals(TicketOutboxState.SENT, updated["pkt-ex"]?.state)
            coVerify(exactly = 1) { driveInbox.upload(any(), any()) }
        }

    @Test
    fun `deliverQueued retries subsequent Drive packet after non-unreachable IOException`() = runTest {
        val driveA = staged("pkt-d1", TicketDestination.Drive)
        val driveB = staged("pkt-d2", TicketDestination.Drive)
        val updated = mutableMapOf<String, TicketOutboxEntry>()
        every { store.list() } returns listOf(driveA, driveB)
        every { store.update(any(), any()) } answers {
            val next = secondArg<TicketOutboxEntry>()
            updated[next.packetId] = next
        }
        coEvery { driveInbox.ensureSignedIn() } returns true
        coEvery { driveInbox.upload(driveA.folder, driveA.manifest) } throws IOException("quota exceeded")
        coEvery { driveInbox.upload(driveB.folder, driveB.manifest) } answers { Unit }

        val repository = repo(StandardTestDispatcher(testScheduler), fakeRemote())
        val report = repository.deliverQueued()

        assertEquals(1, report.delivered)
        assertEquals(1, report.waiting)
        assertEquals(TicketOutboxState.WAITING, updated["pkt-d1"]?.state)
        assertEquals("quota exceeded", updated["pkt-d1"]?.failure)
        assertEquals(TicketOutboxState.SENT, updated["pkt-d2"]?.state)
        coVerify(exactly = 2) { driveInbox.upload(any(), any()) }
    }

    private fun inboxLimitedToOwnFiles(client: GoogleDriveRestClient) = GoogleDriveTicketInboxDataSource(
        context = context,
        drive = client,
        scopePolicy = mockk<GoogleDriveScopePolicy> { every { supportsArbitraryFolderBrowse } returns false },
    )

    @Test
    fun `without full Drive access a Drive packet waits for the user and Drive is never called`() = runTest {
        val client = mockk<GoogleDriveRestClient>()
        val packet = staged("pkt-drive", TicketDestination.Drive)
        val direct = staged("pkt-direct", TicketDestination.ExchangeDirect)
        val updated = mutableMapOf<String, TicketOutboxEntry>()
        every { store.list() } returns listOf(packet, direct)
        every { store.update(any(), any()) } answers {
            val next = secondArg<TicketOutboxEntry>()
            updated[next.packetId] = next
        }

        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(),
            inboxLimitedToOwnFiles(client),
        )
        val report = repository.deliverQueued()

        assertEquals(1, report.delivered)
        assertEquals(1, report.waiting)
        assertEquals(1, report.blocked)
        assertEquals(TicketOutboxState.WAITING, updated["pkt-drive"]?.state)
        assertEquals(TicketOutboxEntry.DRIVE_ROUTE_UNAVAILABLE_FAILURE, updated["pkt-drive"]?.failure)
        assertEquals(TicketOutboxState.SENT, updated["pkt-direct"]?.state)
        assertNull(repository.loadProjects(TicketDestination.Drive))
        verify { client wasNot Called }
    }

    @Test
    fun `without full Drive access a packet an earlier edition sent stops being polled and stays sent`() = runTest {
        val client = mockk<GoogleDriveRestClient>()
        var current = staged("pkt-sent", TicketDestination.Drive, state = TicketOutboxState.SENT)
        every { store.list() } answers { listOf(current) }
        every { store.update(any(), any()) } answers {
            current = current.copy(entry = secondArg())
        }
        val repository = repo(
            StandardTestDispatcher(testScheduler),
            fakeRemote(),
            inboxLimitedToOwnFiles(client),
        )

        val report = DeliverQueuedTicketsUseCase(repository)()

        assertEquals(0, report.awaitingVerdict)
        assertEquals(TicketOutboxState.SENT, current.entry.state)
        assertEquals(TicketOutboxEntry.DRIVE_ROUTE_UNAVAILABLE_FAILURE, current.entry.failure)
        assertTrue(current.entry.isFinished)
        assertTrue(repository.syncStatuses().isSuccess)
        verify(exactly = 1) { store.update(any(), any()) }
        verify { client wasNot Called }
    }

    private companion object {
        const val CREATED_AT_MS = 1_794_389_400_000L
        const val FOLDER_ID = 42L
        const val ACCOUNT_A = "server-a:443/alice"
        const val ACCOUNT_B = "server-b:443/bob"
    }
}
