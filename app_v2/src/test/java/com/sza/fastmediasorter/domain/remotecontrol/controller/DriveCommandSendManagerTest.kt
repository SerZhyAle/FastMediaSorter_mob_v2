package com.sza.fastmediasorter.domain.remotecontrol.controller

import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remotecontrol.DriveCommandTrustState
import com.sza.fastmediasorter.data.remotecontrol.DriveCommandTrustStore
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eVectorsGenerator
import com.sza.fastmediasorter.data.security.e2e.FixedRandom
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketEntry
import com.sza.fastmediasorter.domain.model.transfer.CrossDeviceQueueSnapshot
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandPackets
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandParty
import com.sza.fastmediasorter.domain.model.transfer.DriveConsentRequired
import com.sza.fastmediasorter.domain.model.transfer.DriveSignInRequired
import com.sza.fastmediasorter.domain.model.transfer.DriveTemporarilyUnavailable
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentity
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentitySource
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.transfer.CrossDeviceTransferRepository
import com.sza.fastmediasorter.domain.transfer.DriveChannelSettings
import com.sza.fastmediasorter.domain.transfer.DrivePollState
import com.sza.fastmediasorter.domain.transfer.DriveQueueSnapshots
import com.sza.fastmediasorter.domain.transfer.PollDemand
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DriveCommandSendManagerTest {

    private val controller = E2eVectorsGenerator.self("phone")
    private val target = E2eVectorsGenerator.self("tablet")
    private val controllerRecipient = E2eVectorsGenerator.recipient("phone")

    private val repository = mockk<CrossDeviceTransferRepository>()
    private val enabled = MutableStateFlow(false)
    private val settings = mockk<DriveChannelSettings>(relaxed = true).also {
        coEvery { it.enabled } returns enabled
    }
    private val trustStore = mockk<DriveCommandTrustStore>().also {
        coEvery { it.state(controller.deviceId, target.deviceId, any()) } returns DriveCommandTrustState.TRUSTED
        coEvery { it.trusted(controller.deviceId) } returns mapOf(target.deviceId to target.key.publicKey)
    }
    private val keyStore = mockk<DeviceExchangeE2eKeyStore>().also {
        coEvery { it.keyFor(controller.deviceId) } returns controller.key
    }
    private val identity = mockk<LocalDeviceIdentitySource>().also {
        coEvery { it.current() } returns LocalDeviceIdentity(controller.deviceId, "Phone")
    }
    private val snapshots = FakeSnapshots()

    private fun manager(): DriveCommandSendManager = DriveCommandSendManager(
        repository = repository,
        snapshots = snapshots,
        settings = settings,
        trustStore = trustStore,
        keyStore = keyStore,
        identity = identity,
        random = FixedRandom("drive-command-send-test"),
    )

    private fun outbound(requestId: String = REQUEST_ID): DriveCommandOutbound = DriveCommandOutbound(
        targetDeviceId = target.deviceId,
        targetDeviceName = "PC",
        targetKem = target.key.kem,
        requestId = requestId,
        payload = JsonObject().apply {
            addProperty("v", 1)
            addProperty("verb", "commands")
        },
    )

    private fun resultEntry(requestId: String = REQUEST_ID): CrossDevicePacketEntry {
        val clear = JsonObject().apply {
            addProperty("status", RemoteCommandAnswer.STATUS_DONE)
            addProperty("exit", 0)
        }
        val box = E2eSealedBox.seal(
            clear,
            E2eSealedBox.commandResultContext(requestId),
            target,
            listOf(E2eRecipient(controllerRecipient.deviceId, controllerRecipient.publicKey)),
            FixedRandom("drive-command-result-test"),
        )
        val manifest = DriveCommandPackets.result(
            packetId = "res-$requestId",
            createdAtEpochMs = 1_000L,
            sender = DriveCommandParty(target.deviceId, "PC"),
            controller = DriveCommandParty(controller.deviceId, "Phone"),
            inReplyTo = requestId,
            result = box.toString(),
        )
        return CrossDevicePacketEntry(manifest = manifest, folderId = "folder-$requestId", createdTimeMs = 1_000L)
    }

    @Test
    fun `channel off polls queue directly and returns answer`() = runTest {
        enabled.value = false
        val reply = resultEntry()
        coEvery { repository.publishPacket(any(), any(), any()) } answers { Result.success(firstArg()) }
        coEvery { repository.deletePacket(reply) } returns Result.success(Unit)
        var polls = 0
        coEvery { repository.listQueue() } answers {
            polls++
            val entries = if (polls >= 2) listOf(reply) else emptyList()
            Result.success(CrossDeviceQueueSnapshot(entries, emptyList(), 2_000L))
        }

        val deferred = async { manager().exchange(outbound()) }
        runCurrent()
        advanceTimeBy(DriveCommandSendManager.DIRECT_POLL_INTERVAL_MS * 2 + 1)
        val outcome = deferred.await()

        assertTrue(outcome is RemoteSendOutcome.Answered)
        assertEquals(RemoteCommandAnswer.STATUS_DONE, (outcome as RemoteSendOutcome.Answered).status)
        coVerify(exactly = 2) { repository.listQueue() }
        coVerify(exactly = 1) { repository.deletePacket(reply) }
    }

    @Test
    fun `channel on relies on shared snapshots without direct polling`() = runTest {
        enabled.value = true
        val reply = resultEntry()
        coEvery { repository.publishPacket(any(), any(), any()) } answers { Result.success(firstArg()) }
        coEvery { repository.deletePacket(reply) } returns Result.success(Unit)

        val deferred = async { manager().exchange(outbound()) }
        runCurrent()
        advanceTimeBy(DriveCommandSendManager.DIRECT_POLL_INTERVAL_MS + 1)
        snapshots.emit(CrossDeviceQueueSnapshot(listOf(reply), emptyList(), 2_000L))
        val outcome = deferred.await()

        assertTrue(outcome is RemoteSendOutcome.Answered)
        coVerify(exactly = 0) { repository.listQueue() }
        coVerify(exactly = 1) { repository.deletePacket(reply) }
    }

    @Test
    fun `turning channel on mid-wait stops direct polling and takes shared snapshot`() = runTest {
        enabled.value = false
        val reply = resultEntry()
        coEvery { repository.publishPacket(any(), any(), any()) } answers { Result.success(firstArg()) }
        coEvery { repository.deletePacket(reply) } returns Result.success(Unit)
        coEvery { repository.listQueue() } returns
            Result.success(CrossDeviceQueueSnapshot(emptyList(), emptyList(), 1L))

        val deferred = async { manager().exchange(outbound()) }
        runCurrent()
        advanceTimeBy(DriveCommandSendManager.DIRECT_POLL_INTERVAL_MS + 1)
        coVerify(exactly = 1) { repository.listQueue() }

        enabled.value = true
        runCurrent()
        advanceTimeBy(DriveCommandSendManager.DIRECT_POLL_INTERVAL_MS * 2)
        coVerify(exactly = 1) { repository.listQueue() }

        snapshots.emit(CrossDeviceQueueSnapshot(listOf(reply), emptyList(), 2_000L))
        val outcome = deferred.await()

        assertTrue(outcome is RemoteSendOutcome.Answered)
        coVerify(exactly = 1) { repository.deletePacket(reply) }
    }

    @Test
    fun `turning channel off mid-wait starts direct polling and delivers answer`() = runTest {
        enabled.value = true
        val reply = resultEntry()
        coEvery { repository.publishPacket(any(), any(), any()) } answers { Result.success(firstArg()) }
        coEvery { repository.deletePacket(reply) } returns Result.success(Unit)
        coEvery { repository.listQueue() } returns
            Result.success(CrossDeviceQueueSnapshot(listOf(reply), emptyList(), 2L))

        val deferred = async { manager().exchange(outbound()) }
        runCurrent()
        advanceTimeBy(DriveCommandSendManager.DIRECT_POLL_INTERVAL_MS + 1)
        coVerify(exactly = 0) { repository.listQueue() }

        enabled.value = false
        runCurrent()
        advanceTimeBy(DriveCommandSendManager.DIRECT_POLL_INTERVAL_MS + 1)
        val outcome = deferred.await()

        assertTrue(outcome is RemoteSendOutcome.Answered)
        coVerify(exactly = 1) { repository.listQueue() }
        coVerify(exactly = 1) { repository.deletePacket(reply) }
    }

    @Test
    fun `channel off stops immediately on sign-in or consent failure`() = runTest {
        enabled.value = false
        coEvery { repository.publishPacket(any(), any(), any()) } answers { Result.success(firstArg()) }
        coEvery { repository.listQueue() } returns Result.failure(DriveSignInRequired())

        val first = async { manager().exchange(outbound("req-signin")) }
        runCurrent()
        advanceTimeBy(DriveCommandSendManager.DIRECT_POLL_INTERVAL_MS + 1)
        assertEquals(RemoteSendOutcome.NotSent, first.await())

        coEvery { repository.listQueue() } returns Result.failure(DriveConsentRequired())
        val second = async { manager().exchange(outbound("req-consent")) }
        runCurrent()
        advanceTimeBy(DriveCommandSendManager.DIRECT_POLL_INTERVAL_MS + 1)
        assertEquals(RemoteSendOutcome.NotSent, second.await())
    }

    @Test
    fun `channel off backs off on transient error and recovers`() = runTest {
        enabled.value = false
        val reply = resultEntry()
        coEvery { repository.publishPacket(any(), any(), any()) } answers { Result.success(firstArg()) }
        coEvery { repository.deletePacket(reply) } returns Result.success(Unit)
        var polls = 0
        coEvery { repository.listQueue() } answers {
            polls++
            if (polls == 1) {
                Result.failure(DriveTemporarilyUnavailable(null))
            } else {
                Result.success(CrossDeviceQueueSnapshot(listOf(reply), emptyList(), 2_000L))
            }
        }

        val deferred = async { manager().exchange(outbound()) }
        runCurrent()
        advanceTimeBy(DriveCommandSendManager.DIRECT_POLL_INTERVAL_MS + ONE_SECOND_MS + 1)
        val outcome = deferred.await()

        assertTrue(outcome is RemoteSendOutcome.Answered)
        assertEquals(2, polls)
        coVerify(exactly = 1) { repository.deletePacket(reply) }
    }

    private class FakeSnapshots : DriveQueueSnapshots {
        private val flow = MutableSharedFlow<CrossDeviceQueueSnapshot>(
            replay = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        private val state = MutableStateFlow<DrivePollState>(DrivePollState.Off)
        override val snapshots: SharedFlow<CrossDeviceQueueSnapshot> = flow.asSharedFlow()
        override val pollState: StateFlow<DrivePollState> = state.asStateFlow()
        override fun acquire(demand: PollDemand): AutoCloseable = AutoCloseable { }
        fun emit(snapshot: CrossDeviceQueueSnapshot) {
            flow.tryEmit(snapshot)
        }
    }

    private companion object {
        const val REQUEST_ID = "drive-cmd-req-test-1"
        const val ONE_SECOND_MS = 1_000L
    }
}
