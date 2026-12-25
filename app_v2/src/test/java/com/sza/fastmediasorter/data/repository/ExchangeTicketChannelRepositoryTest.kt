package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTicketClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeWireException
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExchangeTicketChannelRepositoryTest {

    private val client = mockk<DeviceExchangeTicketClient>(relaxed = true)
    private val accounts = mockk<DeviceExchangeAccountRepository>()
    private val e2e = mockk<ExchangeE2eRepository>()
    private val ticketEntryFlow = MutableStateFlow<DeviceExchangeAccountEntry?>(null)

    private fun TestScope.repository(): ExchangeTicketChannelRepository {
        every { accounts.ticketEntry() } returns ticketEntryFlow
        return ExchangeTicketChannelRepository(
            client = client,
            accounts = accounts,
            e2e = e2e,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
    }

    @Test
    fun `status emits NotConfigured when no ticket entry exists`() = runTest {
        ticketEntryFlow.value = null

        val status = repository().status.first()

        assertEquals(TicketDirectChannelStatus.NotConfigured, status)
    }

    @Test
    fun `status emits Ready with sorted receiver names and coalesces concurrent collectors`() = runTest {
        val entry = sampleEntry()
        ticketEntryFlow.value = entry
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val receiver = sampleReceiver(RECEIVER_ID, RECEIVER_NAME)
        val directory = DeviceExchangeDirectory(1L, listOf(receiver), emptyList(), emptyList())
        coEvery { accounts.directory(entry) } coAnswers {
            started.complete(Unit)
            gate.await()
            directory
        }
        coEvery { e2e.sealing(entry, directory.devices) } returns trustedSealing(entry.deviceId, RECEIVER_ID)
        val repository = repository()

        val first = async { repository.status.first() }
        val second = async { repository.available.first() }
        started.await()
        runCurrent()
        gate.complete(Unit)

        assertEquals(TicketDirectChannelStatus.Ready(listOf(RECEIVER_NAME)), first.await())
        assertTrue(second.await())
        coVerify(exactly = 1) { accounts.directory(entry) }
    }

    @Test
    fun `refreshStatus invalidates cached status and queries directory again`() = runTest {
        val entry = sampleEntry()
        ticketEntryFlow.value = entry
        val emptyDirectory = DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList())
        val readyDirectory = DeviceExchangeDirectory(
            2L,
            listOf(sampleReceiver(RECEIVER_ID, RECEIVER_NAME)),
            emptyList(),
            emptyList(),
        )
        coEvery { accounts.directory(entry) } returnsMany listOf(emptyDirectory, readyDirectory)
        coEvery { e2e.sealing(entry, emptyDirectory.devices) } returns trustedSealing(entry.deviceId, null)
        coEvery { e2e.sealing(entry, readyDirectory.devices) } returns trustedSealing(entry.deviceId, RECEIVER_ID)
        val repository = repository()

        assertEquals(TicketDirectChannelStatus.NoReceiver, repository.status.first())
        repository.refreshStatus()
        assertEquals(TicketDirectChannelStatus.Ready(listOf(RECEIVER_NAME)), repository.status.first())
        coVerify(exactly = 2) { accounts.directory(entry) }
    }

    @Test
    fun `wire error emits Unreachable and is not cached for subsequent collectors`() = runTest {
        val entry = sampleEntry()
        ticketEntryFlow.value = entry
        val readyDirectory = DeviceExchangeDirectory(
            3L,
            listOf(sampleReceiver(RECEIVER_ID, RECEIVER_NAME)),
            emptyList(),
            emptyList(),
        )
        coEvery { accounts.directory(entry) } throws
            DeviceExchangeWireException("list was not answered with directory") andThen readyDirectory
        coEvery { e2e.sealing(entry, readyDirectory.devices) } returns trustedSealing(entry.deviceId, RECEIVER_ID)
        val repository = repository()

        assertEquals(TicketDirectChannelStatus.Unreachable, repository.status.first())
        assertEquals(TicketDirectChannelStatus.Ready(listOf(RECEIVER_NAME)), repository.status.first())
        coVerify(exactly = 2) { accounts.directory(entry) }
    }

    private fun sampleEntry() = DeviceExchangeAccountEntry(
        host = "exchange.example.org",
        port = 8443,
        login = "alice",
        deviceId = SELF_ID,
        pinnedCertificate = null,
        features = listOf(DeviceExchangeAccountEntry.FEATURE_TICKETS, DeviceExchangeAccountEntry.FEATURE_SEALED),
    )

    private fun sampleReceiver(deviceId: String, name: String) = SftpRendezvousDevice(
        deviceId = deviceId,
        deviceName = name,
        product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
        productVersion = "2.61",
        platform = SftpRendezvousDevice.PLATFORM_ANDROID,
        roles = listOf(DeviceExchangeEnrollment.ROLE_TICKET_INBOX),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 1_000L,
        writtenAtMs = 1_000L,
        ttlSeconds = 60L,
    )

    private fun trustedSealing(selfId: String, recipientId: String?): ExchangeSealing {
        val self = E2eSelf(selfId, mockk<E2eDeviceKey>(relaxed = true))
        val recipients = recipientId?.let { listOf(E2eRecipient(it, ByteArray(KEY_SIZE))) }.orEmpty()
        return ExchangeSealing(
            self = self,
            recipients = recipients,
            states = emptyMap(),
            trusted = emptyMap(),
        )
    }

    private companion object {
        const val SELF_ID = "SELF-DEVICE-ID"
        const val RECEIVER_ID = "RECEIVER-DEVICE-ID"
        const val RECEIVER_NAME = "Workstation"
        const val KEY_SIZE = 32
    }
}
