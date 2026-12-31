package com.sza.fastmediasorter.ui.exchange

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.AttachmentPin
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeAttachResult
import com.sza.fastmediasorter.domain.model.ExchangeAttachment
import com.sza.fastmediasorter.domain.model.ExchangeAttachmentState
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryListing
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryRules
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryView
import com.sza.fastmediasorter.domain.model.ExchangePinAttempt
import com.sza.fastmediasorter.domain.model.ExchangeSealIssue
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousDriveMetadata
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.usecase.exchange.AttachExchangeResourcesUseCase
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeDirectoryAdapter
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExchangeDirectoryViewModelTest {

    private val useCase = mockk<AttachExchangeResourcesUseCase>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun listingOf(vararg records: SftpRendezvousResource): ExchangeDirectoryListing =
        ExchangeDirectoryRules.listing(
            listOf(ExchangeDirectorySource(SERVER, emptyList(), records.toList(), emptyList())),
            null,
            emptySet(),
            emptySet(),
        )

    private fun viewOf(
        listing: ExchangeDirectoryListing,
        attachments: List<ExchangeAttachment> = emptyList(),
    ) = ExchangeDirectoryView(listing, attachments)

    private fun viewModel(view: ExchangeDirectoryView): ExchangeDirectoryViewModel {
        coEvery { useCase.observe() } returns flowOf(view)
        coEvery { useCase.sync(any()) } returns view
        return ExchangeDirectoryViewModel(useCase, mockk(relaxed = true)).also { it.open() }
    }

    private fun ExchangeDirectoryViewModel.resourceRows() =
        (state.value as ExchangeDirectoryState.Loaded).rows
            .filterIsInstance<ExchangeDirectoryRow.ComputerCard>()
            .flatMap { it.resources }

    private fun asking(vm: ExchangeDirectoryViewModel) = vm.pinPrompt.value as ExchangePinPrompt.Asking

    private fun TestScope.completions(vm: ExchangeDirectoryViewModel): List<List<Long>> {
        val events = mutableListOf<List<Long>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.attachmentsCompleted.toList(events)
        }
        return events
    }

    @Test
    fun `selected resource completion fires only after persistence returns`() = runTest {
        val vm = viewModel(viewOf(listingOf(record("r1", "Public", protectedPin = false))))
        val events = completions(vm)
        val persisted = kotlinx.coroutines.CompletableDeferred<ExchangeAttachResult>()
        coEvery { useCase.attach(any(), any()) } coAnswers { persisted.await() }
        vm.toggle(vm.resourceRows().single(), true)

        vm.attachSelected()
        vm.attachSelected()
        assertTrue(events.isEmpty())
        persisted.complete(ExchangeAttachResult(1, 0, 0, emptyList(), createdResourceIds = listOf(101L)))

        assertEquals(listOf(listOf(101L)), events)
        coVerify(exactly = 1) { useCase.attach(any(), true) }
    }

    @Test
    fun `mixed batch completes after the last protected resource succeeds`() = runTest {
        val listing = listingOf(record("r1", "Public", false), record("r2", "Private"))
        val vm = viewModel(viewOf(listing))
        val events = completions(vm)
        coEvery { useCase.attach(any(), any()) } returns ExchangeAttachResult(
            attached = 1,
            alreadyAttached = 0,
            failed = 0,
            needPin = listOf(ExchangeBinding(SERVER, "r2")),
            createdResourceIds = listOf(11L),
        )
        coEvery { useCase.attachProtected(any(), "4711", any()) } returns ExchangePinAttempt.ACCEPTED
        coEvery { useCase.sync(any()) } returns viewOf(
            listing,
            listOf(
                attachment("r1", AttachmentPin.NONE).copy(localId = 11L),
                attachment("r2", AttachmentPin.SAVED).copy(localId = 22L),
            ),
        )

        vm.attachAll()
        assertTrue(events.isEmpty())
        vm.submitPin("4711")

        assertEquals(ExchangePinPrompt.None, vm.pinPrompt.value)
        assertEquals(listOf(listOf(11L, 22L)), events)
    }

    @Test
    fun `partial failure and empty result leave the wizard open`() = runTest {
        val vm = viewModel(viewOf(listingOf(record("r1", "Public", false))))
        val events = completions(vm)
        coEvery { useCase.attach(any(), any()) } returnsMany listOf(
            ExchangeAttachResult(1, 0, 1, emptyList()),
            ExchangeAttachResult(0, 1, 0, emptyList()),
        )

        vm.attachAll()
        vm.attachAll()

        assertTrue(events.isEmpty())
    }

    @Test
    fun `a protected resource is marked like any other and counts as attachable`() = runTest {
        val vm = viewModel(viewOf(listingOf(record("r1", "Private"))))

        val row = vm.resourceRows().single()

        assertTrue(row.checkable)
        assertTrue((vm.state.value as ExchangeDirectoryState.Loaded).anyAttachable)
    }

    @Test
    fun `attach all asks for each PIN in list order and a skipped one stays unattached`() = runTest {
        val listing = listingOf(record("r1", "First"), record("r2", "Second"))
        val vm = viewModel(viewOf(listing))
        val events = completions(vm)
        coEvery { useCase.attach(any(), any()) } returns ExchangeAttachResult(
            attached = 0,
            alreadyAttached = 0,
            failed = 0,
            needPin = listOf(ExchangeBinding(SERVER, "r1"), ExchangeBinding(SERVER, "r2")),
        )
        coEvery { useCase.attachProtected(any(), "4711", any()) } returns ExchangePinAttempt.ACCEPTED

        vm.attachAll()
        assertEquals("First", asking(vm).resourceName)

        vm.submitPin("4711")
        assertEquals("Second", asking(vm).resourceName)

        vm.skipPin()
        assertEquals(ExchangePinPrompt.None, vm.pinPrompt.value)
        assertTrue(events.isEmpty())
        coVerify(exactly = 1) { useCase.attachProtected(any(), any(), true) }
    }

    @Test
    fun `a refused PIN keeps the prompt open in its refused phase`() = runTest {
        val vm = viewModel(viewOf(listingOf(record("r1", "Private"))))
        coEvery { useCase.attach(any(), any()) } returns
            ExchangeAttachResult(0, 0, 0, listOf(ExchangeBinding(SERVER, "r1")))
        coEvery { useCase.attachProtected(any(), "0000", any()) } returns ExchangePinAttempt.REFUSED
        coEvery { useCase.attachProtected(any(), "4711", any()) } returns ExchangePinAttempt.UNREACHABLE

        vm.attachAll()
        vm.submitPin("0000")
        assertEquals(ExchangePinPhase.REFUSED, asking(vm).phase)

        vm.submitPin("4711")
        assertEquals(ExchangePinPhase.UNREACHABLE, asking(vm).phase)
        assertEquals("Private", asking(vm).resourceName)
    }

    @Test
    fun `an empty PIN is not presented`() = runTest {
        val vm = viewModel(viewOf(listingOf(record("r1", "Private"))))
        coEvery { useCase.attach(any(), any()) } returns
            ExchangeAttachResult(0, 0, 0, listOf(ExchangeBinding(SERVER, "r1")))

        vm.attachAll()
        vm.submitPin("")

        assertEquals(ExchangePinPhase.IDLE, asking(vm).phase)
        coVerify(exactly = 0) { useCase.attachProtected(any(), any(), any()) }
    }

    @Test
    fun `an attached resource that needs its PIN opens a renewing prompt on a tap`() = runTest {
        val vm = viewModel(viewOf(listingOf(record("r1", "Private")), listOf(attachment("r1", AttachmentPin.NEEDED))))
        coEvery { useCase.renewPin(any(), "4711") } returns ExchangePinAttempt.ACCEPTED

        val row = vm.resourceRows().single()
        assertTrue(row.asksPin)
        vm.askPin(row)

        assertTrue(asking(vm).renewing)
        vm.submitPin("4711")

        coVerify(exactly = 1) { useCase.renewPin(any(), "4711") }
        assertEquals(ExchangePinPrompt.None, vm.pinPrompt.value)
    }

    @Test
    fun `rows are grouped under account and Drive source headers with unique device keys`() = runTest {
        val entryA = DeviceExchangeAccountEntry("192.168.1.10", 8443, "alice", "own-a", null)
        val entryB = DeviceExchangeAccountEntry("192.168.1.10", 8443, "bob", "own-b", null)
        val listing = ExchangeDirectoryRules.listing(
            servers = listOf(
                ExchangeDirectorySource(
                    entryA.identity,
                    emptyList(),
                    listOf(record("r1", "lab-family", false)),
                    emptyList()
                ),
                ExchangeDirectorySource(
                    entryB.identity,
                    emptyList(),
                    listOf(record("r2", "photos", false)),
                    emptyList()
                ),
            ),
            drive = ExchangeDirectorySource(
                ExchangeDirectorySource.DRIVE_SOURCE,
                emptyList(),
                listOf(record("r3", "drive-only", false)),
                emptyList(),
            ),
            ownDeviceIds = emptySet(),
            playableModes = emptySet(),
        )
        val view = ExchangeDirectoryView(
            listing = listing,
            attachments = emptyList(),
            sourceEntries = mapOf(entryA.identity to entryA, entryB.identity to entryB),
        )
        val vm = viewModel(view)

        val rows = (vm.state.value as ExchangeDirectoryState.Loaded).rows
        val headers = rows.filterIsInstance<ExchangeDirectoryRow.SourceHeader>()
        val cards = rows.filterIsInstance<ExchangeDirectoryRow.ComputerCard>()

        assertEquals(3, headers.size)
        assertEquals("alice - 192.168.1.10:8443", headers[0].label)
        assertEquals("bob - 192.168.1.10:8443", headers[1].label)
        assertTrue(headers[2].isDrive)
        assertEquals(
            listOf(entryA.identity, entryB.identity, ExchangeDirectorySource.DRIVE_SOURCE),
            cards.map { it.sourceKey }
        )
    }

    @Test
    fun `a tap on an attached resource that holds its PIN opens nothing`() = runTest {
        val vm = viewModel(viewOf(listingOf(record("r1", "Private")), listOf(attachment("r1", AttachmentPin.SAVED))))

        vm.askPin(vm.resourceRows().single())

        assertEquals(ExchangePinPrompt.None, vm.pinPrompt.value)
    }

    @Test
    fun `partial batch exposes created ids for dialog dismiss cleanup`() = runTest {
        val vm = viewModel(viewOf(listingOf(record("r1", "Public", false), record("r2", "Private"))))
        val events = completions(vm)
        coEvery { useCase.attach(any(), any()) } returns ExchangeAttachResult(
            attached = 1,
            alreadyAttached = 0,
            failed = 1,
            needPin = emptyList(),
            createdResourceIds = listOf(55L),
        )

        vm.attachAll()

        assertTrue(events.isEmpty())
        assertEquals(listOf(55L), vm.consumePendingCreatedResourceIds())
        assertTrue(vm.consumePendingCreatedResourceIds().isEmpty())
    }

    @Test
    fun `drive-only unreachable source does not report unreachable servers`() = runTest {
        val driveOnlyUnreachable = ExchangeDirectoryListing(
            devices = emptyList(),
            listedSources = emptySet(),
            unreachableSources = setOf(ExchangeDirectorySource.DRIVE_SOURCE),
        )
        val vm = viewModel(viewOf(driveOnlyUnreachable))

        assertEquals(0, (vm.state.value as ExchangeDirectoryState.Loaded).unreachable)

        val serverAndDriveUnreachable = ExchangeDirectoryListing(
            devices = emptyList(),
            listedSources = emptySet(),
            unreachableSources = setOf(SERVER, ExchangeDirectorySource.DRIVE_SOURCE),
        )
        val vmWithServer = viewModel(viewOf(serverAndDriveUnreachable))

        assertEquals(1, (vmWithServer.state.value as ExchangeDirectoryState.Loaded).unreachable)
    }

    @Test
    fun `online unaddressed sealed-failed resource shows waiting hint and auto-refreshes until keys arrive`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val updates = MutableSharedFlow<ExchangeDirectoryView>(replay = 1)
            every { useCase.observe() } returns updates
            every { useCase.refresh() } just Runs
            val vm = ExchangeDirectoryViewModel(useCase, mockk(relaxed = true)).also { it.open() }

            val sealedPending = record("r1", "Photos", protectedPin = false).copy(
                descriptor = null,
                sealIssue = ExchangeSealIssue.SEALED_FAILED,
                sealNotAddressed = true,
            )
            updates.emit(viewOf(listingOf(sealedPending)))

            val waitingState = vm.state.value as ExchangeDirectoryState.Loaded
            assertTrue(waitingState.awaitingSealRefresh)
            assertTrue(vm.resourceRows().single().awaitingSealRefresh)
            assertEquals(
                R.string.exchange_directory_resource_waiting_keys,
                ExchangeDirectoryAdapter.resourceText(vm.resourceRows().single()),
            )

            advanceTimeBy(ExchangeDirectoryViewModel.SEAL_REFRESH_INTERVAL_MS)
            runCurrent()
            verify(exactly = 1) { useCase.refresh() }

            // Transient pending snapshot during refresh keeps existing rows visible without flicker.
            updates.emit(viewOf(ExchangeDirectoryListing(emptyList(), emptySet(), emptySet(), pending = true)))
            assertEquals(1, vm.resourceRows().size)

            updates.emit(viewOf(listingOf(record("r1", "Photos", protectedPin = false))))
            val resolvedState = vm.state.value as ExchangeDirectoryState.Loaded
            assertFalse(resolvedState.awaitingSealRefresh)
            assertTrue(resolvedState.anyAttachable)
            assertFalse(vm.resourceRows().single().awaitingSealRefresh)
            assertEquals(
                R.string.exchange_devices_device_online,
                ExchangeDirectoryAdapter.resourceText(vm.resourceRows().single()),
            )

            advanceTimeBy(ExchangeDirectoryViewModel.SEAL_REFRESH_INTERVAL_MS * 3)
            runCurrent()
            verify(exactly = 1) { useCase.refresh() }
            vm.close()
        }

    @Test
    fun `online unaddressed sealed-failed resource falls back to sealed-failed after timeout`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val updates = MutableSharedFlow<ExchangeDirectoryView>(replay = 1)
        every { useCase.observe() } returns updates
        every { useCase.refresh() } just Runs
        val vm = ExchangeDirectoryViewModel(useCase, mockk(relaxed = true)).also { it.open() }

        val sealedPending = record("r1", "Photos", protectedPin = false).copy(
            descriptor = null,
            sealIssue = ExchangeSealIssue.SEALED_FAILED,
            sealNotAddressed = true,
        )
        updates.emit(viewOf(listingOf(sealedPending)))

        val fullWindowMs = ExchangeDirectoryViewModel.SEAL_REFRESH_INTERVAL_MS *
            (ExchangeDirectoryViewModel.SEAL_REFRESH_MAX_ATTEMPTS + 1)
        advanceTimeBy(fullWindowMs)
        runCurrent()

        verify(exactly = ExchangeDirectoryViewModel.SEAL_REFRESH_MAX_ATTEMPTS) { useCase.refresh() }
        val timedOut = vm.state.value as ExchangeDirectoryState.Loaded
        assertFalse(timedOut.awaitingSealRefresh)
        assertFalse(vm.resourceRows().single().awaitingSealRefresh)
        assertEquals(
            R.string.exchange_failure_sealed_failed,
            ExchangeDirectoryAdapter.resourceText(vm.resourceRows().single()),
        )
        vm.close()
    }

    @Test
    fun `permanent sealed-failed without not-addressed flag does not auto-refresh`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val updates = MutableSharedFlow<ExchangeDirectoryView>(replay = 1)
        every { useCase.observe() } returns updates
        every { useCase.refresh() } just Runs
        val vm = ExchangeDirectoryViewModel(useCase, mockk(relaxed = true)).also { it.open() }

        val broken = record("r1", "Photos", protectedPin = false).copy(
            descriptor = null,
            sealIssue = ExchangeSealIssue.SEALED_FAILED,
            sealNotAddressed = false,
        )
        updates.emit(viewOf(listingOf(broken)))

        val state = vm.state.value as ExchangeDirectoryState.Loaded
        assertFalse(state.awaitingSealRefresh)
        assertEquals(
            R.string.exchange_failure_sealed_failed,
            ExchangeDirectoryAdapter.resourceText(vm.resourceRows().single()),
        )

        advanceTimeBy(ExchangeDirectoryViewModel.SEAL_REFRESH_INTERVAL_MS * 2)
        runCurrent()
        verify(exactly = 0) { useCase.refresh() }
        vm.close()
    }

    @Test
    fun `closing the dialog cancels pending sealed refresh`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val updates = MutableSharedFlow<ExchangeDirectoryView>(replay = 1)
        every { useCase.observe() } returns updates
        every { useCase.refresh() } just Runs
        val vm = ExchangeDirectoryViewModel(useCase, mockk(relaxed = true)).also { it.open() }

        val sealedPending = record("r1", "Photos", protectedPin = false).copy(
            descriptor = null,
            sealIssue = ExchangeSealIssue.SEALED_FAILED,
            sealNotAddressed = true,
        )
        updates.emit(viewOf(listingOf(sealedPending)))
        vm.close()

        advanceTimeBy(ExchangeDirectoryViewModel.SEAL_REFRESH_INTERVAL_MS * 3)
        runCurrent()
        verify(exactly = 0) { useCase.refresh() }
    }

    @Test
    fun `includeSubfolders toggle defaults true and forwards false to attach and attachProtected`() = runTest {
        val listing = listingOf(record("r1", "Public", false), record("r2", "Private", true))
        val vm = viewModel(viewOf(listing))
        assertTrue(vm.includeSubfolders.value)

        coEvery { useCase.attach(any(), false) } returns ExchangeAttachResult(
            attached = 1,
            alreadyAttached = 0,
            failed = 0,
            needPin = listOf(ExchangeBinding(SERVER, "r2")),
        )
        coEvery { useCase.attachProtected(any(), "4711", false) } returns ExchangePinAttempt.ACCEPTED

        vm.setIncludeSubfolders(false)
        assertFalse(vm.includeSubfolders.value)
        vm.attachAll()
        vm.submitPin("4711")

        coVerify(exactly = 1) { useCase.attach(any(), false) }
        coVerify(exactly = 1) { useCase.attachProtected(any(), "4711", false) }
    }

    @Test
    fun `single non-drive source omits header and duplicate folder names show path hint`() = runTest {
        val listing = listingOf(
            record("r1", "photos", false).copy(root = "/photos"),
            record("r2", "PHOTOS", false).copy(root = "/PHOTOS"),
            record("r3", "Music", false).copy(root = "/Music"),
        )
        val vm = viewModel(viewOf(listing))
        val rows = (vm.state.value as ExchangeDirectoryState.Loaded).rows

        assertTrue(rows.filterIsInstance<ExchangeDirectoryRow.SourceHeader>().isEmpty())
        val resources = vm.resourceRows().associateBy { it.item.record.resourceId }
        assertEquals("/photos", resources["r1"]?.disambiguationHint)
        assertEquals("/PHOTOS", resources["r2"]?.disambiguationHint)
        assertEquals(null, resources["r3"]?.disambiguationHint)
    }

    @Test
    fun `device with shared files sorts before empty device and selectedCount tracks toggled folders`() = runTest {
        val emptyPc = testDevice("pc-empty", "STAGING", "fms-windows")
        val populatedPc = testDevice("pc", "W25", "fms-windows")
        val listing = ExchangeDirectoryRules.listing(
            listOf(
                ExchangeDirectorySource(
                    SERVER,
                    listOf(emptyPc, populatedPc),
                    listOf(record("r1", "Photos", false), record("r2", "Music", false)),
                    emptyList(),
                )
            ),
            null,
            emptySet(),
            emptySet(),
        )
        val vm = viewModel(viewOf(listing))
        val initial = vm.state.value as ExchangeDirectoryState.Loaded
        assertEquals(0, initial.selectedCount)
        val cards = initial.rows.filterIsInstance<ExchangeDirectoryRow.ComputerCard>()
        assertEquals(listOf("W25", "STAGING"), cards.map { it.computerName })
        assertEquals(2, cards[0].resources.size)
        assertTrue(cards[1].resources.isEmpty())

        val resources = vm.resourceRows()
        vm.toggle(resources[0], true)
        assertEquals(1, (vm.state.value as ExchangeDirectoryState.Loaded).selectedCount)
        vm.toggle(resources[1], true)
        assertEquals(2, (vm.state.value as ExchangeDirectoryState.Loaded).selectedCount)
        vm.toggle(resources[0], false)
        assertEquals(1, (vm.state.value as ExchangeDirectoryState.Loaded).selectedCount)
    }

    @Test
    fun `multiple programs on one computer merge into one card and non-sharing programs are omitted`() = runTest {
        val producer = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER)
        val receiver = listOf(SftpRendezvousDevice.ROLE_RECEIVER)
        val devices = listOf(
            testDevice("s21-fms", "Galaxy S21+ 5G (FMS)", "fms-android", "android", producer),
            testDevice("s21-streams", "Galaxy S21+ 5G (StreamsPlayer)", "streamsplayer-android", "android", receiver),
            testDevice("hw-cyrflip", "HW11 (CyrFlip)", "cyrflip-windows", "windows"),
            testDevice("hw-fms", "HW11 (FMS Share)", "fms-windows", "windows", producer),
        )
        val hwDrive = record("r-hw", "sys500", false).copy(deviceId = "hw-fms")
        val listing = ExchangeDirectoryRules.listing(
            listOf(ExchangeDirectorySource(SERVER, devices, listOf(hwDrive), emptyList())),
            null,
            emptySet(),
            emptySet(),
        )
        val vm = viewModel(viewOf(listing))
        val cards = (vm.state.value as ExchangeDirectoryState.Loaded).rows
            .filterIsInstance<ExchangeDirectoryRow.ComputerCard>()

        assertEquals(listOf("HW11", "Galaxy S21+ 5G"), cards.map { it.computerName })
        assertEquals(listOf("sys500"), cards[0].resources.map { it.item.record.name })
        assertTrue(cards[1].resources.isEmpty())
    }

    @Test
    fun `attached resources expose open state and suppress Connect when nothing is attachable`() = runTest {
        val openAttachment = attachment("r1", AttachmentPin.NONE).copy(localId = 42L, name = "sys500")
        val pinAttachment = attachment("r2", AttachmentPin.NEEDED).copy(localId = 43L, name = "Private")
        val listing = listingOf(record("r1", "sys500", false), record("r2", "Private", true))
        val vm = viewModel(viewOf(listing, listOf(openAttachment, pinAttachment)))
        val state = vm.state.value as ExchangeDirectoryState.Loaded
        val rows = vm.resourceRows().associateBy { it.item.record.resourceId }

        assertFalse(state.anyAttachable)
        assertEquals(0, state.selectedCount)
        assertEquals(42L, rows["r1"]?.attachedResourceId)
        assertTrue(rows["r1"]?.canOpen == true)
        assertEquals(43L, rows["r2"]?.attachedResourceId)
        assertFalse(rows["r2"]?.canOpen == true)
        assertTrue(rows["r2"]?.asksPin == true)
    }

    @Test
    fun `dead stale first server is hidden when live second server is online and active offline is named`() =
        runTest {
            val baseNow = 1_760_000_000_000L
            val deadFirst = testEntry("dead.example.org", "alice", "own-dead", baseNow - FOUR_DAYS_MS)
            val recentFirst = testEntry("recent.example.org", "alice", "own-recent", baseNow - ONE_HOUR_MS)
            val liveSecond = testEntry("live.example.org", "bob", "own-live", baseNow)

            val staleAndLive = ExchangeDirectoryListing(
                emptyList(),
                setOf(liveSecond.identity),
                setOf(deadFirst.identity),
            )
            val vmStale = viewModel(
                ExchangeDirectoryView(
                    staleAndLive,
                    emptyList(),
                    sourceEntries = mapOf(deadFirst.identity to deadFirst, liveSecond.identity to liveSecond),
                ),
            ).also { it.nowMs = { baseNow } }
            vmStale.open()
            val staleState = vmStale.state.value as ExchangeDirectoryState.Loaded
            assertEquals(0, staleState.unreachable)
            assertTrue(staleState.unreachableServerNames.isEmpty())

            val recentAndLive = ExchangeDirectoryListing(
                emptyList(),
                setOf(liveSecond.identity),
                setOf(recentFirst.identity),
            )
            val vmRecent = viewModel(
                ExchangeDirectoryView(
                    recentAndLive,
                    emptyList(),
                    sourceEntries = mapOf(recentFirst.identity to recentFirst, liveSecond.identity to liveSecond),
                ),
            ).also { it.nowMs = { baseNow } }
            vmRecent.open()
            val recentState = vmRecent.state.value as ExchangeDirectoryState.Loaded
            assertEquals(1, recentState.unreachable)
            assertEquals(listOf(recentFirst.serverLabel()), recentState.unreachableServerNames)

            val onlyDead = ExchangeDirectoryListing(emptyList(), emptySet(), setOf(deadFirst.identity))
            val vmOnlyDead = viewModel(
                ExchangeDirectoryView(onlyDead, emptyList(), sourceEntries = mapOf(deadFirst.identity to deadFirst)),
            ).also { it.nowMs = { baseNow } }
            vmOnlyDead.open()
            val onlyDeadState = vmOnlyDead.state.value as ExchangeDirectoryState.Loaded
            assertEquals(1, onlyDeadState.unreachable)
            assertEquals(listOf(deadFirst.serverLabel()), onlyDeadState.unreachableServerNames)
        }

    @Test
    fun `offline empty account sorts after live working account and folds until toggled`() = runTest {
        val offlineEntry = testEntry("old.example.org", "alice", "own-old", 1_000L)
        val liveEntry = testEntry("live.example.org", "bob", "own-live", 2_000L)
        val offlineDevice = testDevice("old-pc", "STAGING", "fms-windows", "windows").copy(
            presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
        )
        val liveDevice = testDevice("live-pc", "SZAMEDIA", "fms-windows", "windows")
        val liveFolder = record("r-live", "photos", false).copy(deviceId = "live-pc")
        val listing = ExchangeDirectoryRules.listing(
            servers = listOf(
                ExchangeDirectorySource(offlineEntry.identity, listOf(offlineDevice), emptyList(), emptyList()),
                ExchangeDirectorySource(liveEntry.identity, listOf(liveDevice), listOf(liveFolder), emptyList()),
            ),
            drive = null,
            ownDeviceIds = emptySet(),
            playableModes = emptySet(),
        )
        val vm = viewModel(
            ExchangeDirectoryView(
                listing = listing,
                attachments = emptyList(),
                sourceEntries = mapOf(offlineEntry.identity to offlineEntry, liveEntry.identity to liveEntry),
            ),
        )

        val initialRows = (vm.state.value as ExchangeDirectoryState.Loaded).rows
        val initialHeaders = initialRows.filterIsInstance<ExchangeDirectoryRow.SourceHeader>()
        assertEquals(listOf(liveEntry.identity, offlineEntry.identity), initialHeaders.map { it.sourceKey })
        assertFalse(initialHeaders[0].collapsible)
        assertTrue(initialHeaders[0].expanded)
        assertTrue(initialHeaders[1].collapsible)
        assertFalse(initialHeaders[1].expanded)
        assertEquals(1, initialHeaders[1].hiddenDeviceCount)
        assertEquals(
            listOf("SZAMEDIA"),
            initialRows.filterIsInstance<ExchangeDirectoryRow.ComputerCard>().map { it.computerName },
        )

        vm.toggleSourceExpanded(offlineEntry.identity)
        val expandedRows = (vm.state.value as ExchangeDirectoryState.Loaded).rows
        val expandedHeaders = expandedRows.filterIsInstance<ExchangeDirectoryRow.SourceHeader>()
        assertTrue(expandedHeaders[1].expanded)
        assertEquals(
            listOf("SZAMEDIA", "STAGING"),
            expandedRows.filterIsInstance<ExchangeDirectoryRow.ComputerCard>().map { it.computerName },
        )
    }

    @Test
    fun `online open device sorts first and drives sort before folders with windows flag`() = runTest {
        val offlineWithShare = testDevice("off-pc", "ALPHA", "fms-windows", "windows").copy(
            presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
        )
        val onlineEmpty = testDevice("empty-phone", "BETA", "fms-android", "android")
        val onlineWithShares = testDevice("on-pc", "SZAMEDIA", "fms-windows", "windows")
        val folder = record("r-folder", "photos", false).copy(deviceId = "on-pc")
        val driveE = record("r-e", "Backup", false).copy(
            deviceId = "on-pc",
            drive = SftpRendezvousDriveMetadata(letter = "E", driveType = SftpRendezvousDriveMetadata.DRIVE_TYPE_FIXED),
        )
        val driveC = record("r-c", "System", false).copy(
            deviceId = "on-pc",
            drive = SftpRendezvousDriveMetadata(letter = "C", driveType = SftpRendezvousDriveMetadata.DRIVE_TYPE_FIXED),
        )
        val offlineFolder = record("r-off", "Archive", false).copy(
            deviceId = "off-pc",
            presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
        )
        val listing = ExchangeDirectoryRules.listing(
            servers = listOf(
                ExchangeDirectorySource(
                    SERVER,
                    listOf(offlineWithShare, onlineEmpty, onlineWithShares),
                    listOf(offlineFolder, folder, driveE, driveC),
                    emptyList(),
                ),
            ),
            drive = null,
            ownDeviceIds = emptySet(),
            playableModes = emptySet(),
        )
        val vm = viewModel(viewOf(listing))
        val cards = (vm.state.value as ExchangeDirectoryState.Loaded).rows
            .filterIsInstance<ExchangeDirectoryRow.ComputerCard>()

        assertEquals(listOf("SZAMEDIA", "ALPHA", "BETA"), cards.map { it.computerName })
        assertTrue(cards[0].isWindows)
        assertTrue(cards[1].isWindows)
        assertFalse(cards[2].isWindows)
        assertEquals(listOf("r-c", "r-e", "r-folder"), cards[0].resources.map { it.item.record.resourceId })
    }

    private companion object {
        const val ONE_HOUR_MS = 3_600_000L
        const val FOUR_DAYS_MS = 4L * 24L * ONE_HOUR_MS
    }
}

private const val SERVER = "exchange.example.org:8443/alice"

private fun record(id: String, name: String, protectedPin: Boolean = true) = SftpRendezvousResource(
    resourceId = id,
    deviceId = "pc",
    kind = SftpRendezvousResource.KIND_SFTP_SHARE,
    name = name,
    descriptor = "FMSSFTP2:synthetic",
    updatedAtMs = 0L,
    writtenAtMs = 0L,
    ttlSeconds = 0L,
    root = "/$name",
    presence = SftpRendezvousDevice.PRESENCE_ONLINE,
    pinProtected = protectedPin,
    protectionScheme = if (protectedPin) SftpRendezvousResource.PROTECTION_PIN_V1 else null,
)

private fun attachment(id: String, pin: AttachmentPin) = ExchangeAttachment(
    localId = 1L,
    name = "Private",
    binding = ExchangeBinding(SERVER, id),
    state = ExchangeAttachmentState.AVAILABLE,
    pin = pin,
)

private fun testDevice(
    id: String,
    name: String,
    product: String,
    platform: String? = null,
    roles: List<String> = emptyList(),
) = SftpRendezvousDevice(
    deviceId = id,
    deviceName = name,
    product = product,
    productVersion = null,
    platform = platform,
    roles = roles,
    presence = SftpRendezvousDevice.PRESENCE_ONLINE,
    updatedAtMs = 0L,
    writtenAtMs = 0L,
    ttlSeconds = 0L,
)

private fun testEntry(host: String, login: String, deviceId: String, lastAnsweredAtMs: Long) =
    DeviceExchangeAccountEntry(
        host = host,
        port = 8443,
        login = login,
        deviceId = deviceId,
        pinnedCertificate = null,
        lastAnsweredAtMs = lastAnsweredAtMs,
    )
