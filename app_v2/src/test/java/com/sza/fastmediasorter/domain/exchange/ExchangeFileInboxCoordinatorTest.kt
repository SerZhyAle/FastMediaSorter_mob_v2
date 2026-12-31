package com.sza.fastmediasorter.domain.exchange

import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeControlEvent
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.usecase.exchange.ReceiveExchangeFilesUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ExchangeFileInboxCoordinatorTest {

    private val entryA = entry("alice", features = listOf("files", "sealed"))
    private val guestEntry = entry("guest", features = listOf("files", "sealed"), kind = "guest")
    private val welcome = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME)
    private val fileArrived = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_FILE_ARRIVED) {
        addProperty(DeviceExchangeEnvelope.KEY_COUNT, 1)
    }

    private val tunnelEvents = MutableSharedFlow<DeviceExchangeEnvelope>(extraBufferCapacity = BUFFER)
    private val receiverEvents = MutableSharedFlow<ExchangeControlEvent>(extraBufferCapacity = BUFFER)
    private val entriesFlow = MutableStateFlow(listOf(entryA))
    private val runs = AtomicInteger()

    private val tunnel = mockk<SftpServerTunnelManager> {
        every { controlEvents } returns tunnelEvents
        every { liveEntry } returns entryA
    }
    private val receivers = mockk<ExchangeReceiverControlStreams> {
        every { events } returns receiverEvents
    }
    private val accounts = mockk<DeviceExchangeAccountRepository> {
        every { entries } returns entriesFlow
    }
    private val receiveFiles = mockk<ReceiveExchangeFilesUseCase>()
    private val managerScope = CoroutineScope(Dispatchers.Unconfined)

    @Before
    fun setUp() {
        coEvery { receiveFiles.invoke(any()) } coAnswers {
            runs.incrementAndGet()
            1
        }
    }

    @After
    fun tearDown() {
        runBlocking { managerScope.coroutineContext.job.cancelAndJoin() }
    }

    @Test
    fun `file-arrived and welcome on receiver and tunnel streams trigger sync`() = runBlocking {
        val coordinator = coordinator()
        coordinator.start()

        receiverEvents.emit(ExchangeControlEvent(entryA, fileArrived))
        awaitRuns(1)

        tunnelEvents.emit(welcome)
        awaitRuns(2)
        assertEquals(2, runs.get())
    }

    @Test
    fun `unrelated frames and guest welcome run nothing`() = runBlocking {
        val coordinator = coordinator()
        coordinator.start()

        receiverEvents.emit(ExchangeControlEvent(guestEntry, welcome))
        tunnelEvents.emit(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CAST_OFFER))
        delay(SETTLE_MS)
        assertEquals(0, runs.get())

        tunnelEvents.emit(fileArrived)
        awaitRuns(1)
        assertEquals(1, runs.get())
    }

    @Test
    fun `not-permitted suppresses welcome and periodic polls until enrollment changes`() = runBlocking {
        coEvery { receiveFiles.invoke(any()) } coAnswers {
            if (runs.incrementAndGet() == 1) ReceiveExchangeFilesUseCase.RESULT_NOT_PERMITTED else 1
        }
        val coordinator = coordinator(syncIntervalMs = SHORT_PERIOD_MS)
        coordinator.start()

        tunnelEvents.emit(welcome)
        awaitRuns(1)

        tunnelEvents.emit(welcome)
        receiverEvents.emit(ExchangeControlEvent(entryA, welcome))
        delay(SETTLE_MS)
        assertEquals(1, runs.get())

        val reenrolled = entryA.copy(deviceId = "BBBBBBBBBBBBBBBBBBBBBB")
        every { tunnel.liveEntry } returns reenrolled
        entriesFlow.value = listOf(reenrolled)
        tunnelEvents.emit(welcome)
        // The short periodic sweep keeps polling once suppression lifts, so only the lower bound is stable.
        awaitRuns(2)
    }

    @Test
    fun `file-arrived push clears not-permitted suppression`() = runBlocking {
        coEvery { receiveFiles.invoke(any()) } coAnswers {
            if (runs.incrementAndGet() == 1) ReceiveExchangeFilesUseCase.RESULT_NOT_PERMITTED else 1
        }
        val coordinator = coordinator()
        coordinator.start()

        tunnelEvents.emit(welcome)
        awaitRuns(1)

        tunnelEvents.emit(welcome)
        delay(SETTLE_MS)
        assertEquals(1, runs.get())

        tunnelEvents.emit(fileArrived)
        awaitRuns(2)
        assertEquals(2, runs.get())
    }

    @Test
    fun `removing and re-adding account clears not-permitted suppression`() = runBlocking {
        coEvery { receiveFiles.invoke(any()) } coAnswers {
            if (runs.incrementAndGet() == 1) ReceiveExchangeFilesUseCase.RESULT_NOT_PERMITTED else 1
        }
        val coordinator = coordinator()
        coordinator.start()

        tunnelEvents.emit(welcome)
        awaitRuns(1)

        entriesFlow.value = emptyList()
        entriesFlow.value = listOf(entryA)
        tunnelEvents.emit(welcome)
        awaitRuns(2)
        assertEquals(2, runs.get())
    }

    private fun coordinator(syncIntervalMs: Long = LONG_PERIOD_MS) = ExchangeFileInboxCoordinator(
        tunnel = tunnel,
        receivers = receivers,
        accounts = accounts,
        receiveFiles = receiveFiles,
        scope = managerScope,
        ioDispatcher = Dispatchers.Unconfined,
        syncIntervalMs = syncIntervalMs,
    )

    private suspend fun awaitRuns(target: Int) = withTimeout(TIMEOUT_MS) {
        while (runs.get() < target) delay(POLL_MS)
    }

    private fun entry(
        login: String,
        features: List<String>,
        kind: String = "member",
    ) = DeviceExchangeAccountEntry(
        host = "exchange.example",
        port = PORT,
        login = login,
        deviceId = "AAAAAAAAAAAAAAAAAAAAAA",
        pinnedCertificate = null,
        features = features,
        accountKind = kind,
    )

    private companion object {
        const val BUFFER = 16
        const val PORT = 8443
        const val TIMEOUT_MS = 5_000L
        const val POLL_MS = 10L
        const val SETTLE_MS = 150L
        const val SHORT_PERIOD_MS = 30L
        const val LONG_PERIOD_MS = 3_600_000L
    }
}
