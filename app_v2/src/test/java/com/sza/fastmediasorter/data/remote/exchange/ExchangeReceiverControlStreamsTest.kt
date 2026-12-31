package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import timber.log.Timber
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException

/** S4421: a non-outgoing entry receives casts on its own stream and answers on that same stream. */
class ExchangeReceiverControlStreamsTest {

    private val entry = DeviceExchangeAccountEntry(
        host = "exchange.example",
        port = 8443,
        login = "second",
        deviceId = "AAAAAAAAAAAAAAAAAAAAAA",
        pinnedCertificate = null,
    )

    private val offer = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CAST_OFFER)
    private val answer = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_CAST_ANSWER)

    @Test
    fun `an offer read on an entry's stream is emitted with that entry and answered on it`() = runBlocking {
        val closed = CountDownLatch(1)
        val session = blockingSession(listOf(offer), closed)
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery { client.openAuthenticated(entry, any()) } returns session
        val streams = ExchangeReceiverControlStreams(client, Dispatchers.IO)

        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_MS) {
                streams.events.first { it.envelope.type == DeviceExchangeEnvelope.TYPE_CAST_OFFER }
            }
        }
        val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }

        val received = event.await()
        assertEquals(entry, received.entry)
        assertEquals(DeviceExchangeEnvelope.TYPE_CAST_OFFER, received.envelope.type)
        assertTrue(streams.send(entry.identity, answer))
        verify { session.send(answer) }
        run.cancelAndJoin()
        assertTrue(closed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a connected stream emits the welcome marker and then a notes_changed of its entry`() = runBlocking {
        val closed = CountDownLatch(1)
        val notesChanged = DeviceExchangeEnvelope.of(ExchangeNotesEnvelopes.TYPE_NOTES_CHANGED)
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery { client.openAuthenticated(entry, any()) } returns blockingSession(listOf(notesChanged), closed)
        val streams = ExchangeReceiverControlStreams(client, Dispatchers.IO)

        val events = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_MS) { streams.events.take(2).toList() }
        }
        val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }

        val received = events.await()
        assertEquals(
            listOf(DeviceExchangeEnvelope.TYPE_WELCOME, ExchangeNotesEnvelopes.TYPE_NOTES_CHANGED),
            received.map { it.envelope.type },
        )
        assertTrue(received.all { it.entry == entry })
        run.cancelAndJoin()
        assertTrue(closed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a lent stream carries the answers and its cast messages`() = runBlocking {
        val streams = ExchangeReceiverControlStreams(mockk(), Dispatchers.IO)
        val lentSession = mockk<DeviceExchangeSession>(relaxed = true)

        streams.lend(entry, lentSession)
        val event = async(start = CoroutineStart.UNDISPATCHED) { streams.events.first() }
        streams.deliver(entry, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_DIRECTORY))
        streams.deliver(entry, offer)

        assertEquals(DeviceExchangeEnvelope.TYPE_CAST_OFFER, withTimeout(TIMEOUT_MS) { event.await() }.envelope.type)
        assertTrue(streams.send(entry.identity, answer))
        verify { lentSession.send(answer) }
        streams.giveBack(entry, lentSession)
        assertFalse(streams.send(entry.identity, answer))
    }

    @Test
    fun `an own stream that connects while the entry is lent is closed and never serves`() = runBlocking {
        val connecting = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        val ownSession = blockingSession(emptyList(), closed)
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery { client.openAuthenticated(entry, any()) } coAnswers {
            connecting.complete(Unit)
            proceed.await()
            ownSession
        }
        val streams = ExchangeReceiverControlStreams(client, Dispatchers.IO)
        val lentSession = mockk<DeviceExchangeSession>(relaxed = true)

        val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }
        withTimeout(TIMEOUT_MS) { connecting.await() }
        streams.lend(entry, lentSession)
        proceed.complete(Unit)

        assertTrue(closed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertTrue(streams.send(entry.identity, answer))
        verify { lentSession.send(answer) }
        verify(exactly = 0) { ownSession.send(any()) }
        run.cancelAndJoin()
    }

    @Test
    fun `pauses reconnect while offline and resumes when network returns`() = runBlocking {
        val closed = CountDownLatch(1)
        val online = MutableStateFlow(false)
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery { client.openAuthenticated(entry, any()) } returns blockingSession(emptyList(), closed)
        val streams = ExchangeReceiverControlStreams(client, Dispatchers.IO, internetAvailable = online)

        val welcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_MS) {
                streams.events.first { it.envelope.type == DeviceExchangeEnvelope.TYPE_WELCOME }
            }
        }
        val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }
        delay(OFFLINE_SETTLE_MS)
        coVerify(exactly = 0) { client.openAuthenticated(any(), any()) }

        online.value = true
        assertEquals(DeviceExchangeEnvelope.TYPE_WELCOME, welcome.await().envelope.type)
        run.cancelAndJoin()
        assertTrue(closed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `logs concise single line on expected offline ConnectException and keeps stacktrace on SSLException`() =
        runBlocking {
            val logs = CopyOnWriteArrayList<Pair<String, Throwable?>>()
            val tree = object : Timber.Tree() {
                override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                    logs.add(message to t)
                }
            }
            Timber.plant(tree)
            val online = MutableStateFlow(true)
            val attempt = AtomicInteger(0)
            val terminalReached = CountDownLatch(1)
            val client = mockk<DeviceExchangeAccountClient>()
            coEvery { client.openAuthenticated(entry, any()) } answers {
                when (attempt.getAndIncrement()) {
                    0 -> throw ConnectException("connect failed: ENETUNREACH")
                    1 -> throw SSLHandshakeException("tls failure")
                    else -> {
                        terminalReached.countDown()
                        throw DeviceExchangeNotEnrolledException()
                    }
                }
            }
            val streams = ExchangeReceiverControlStreams(client, Dispatchers.IO, internetAvailable = online)
            val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }
            try {
                // Toggle offline->online after first failure so the second attempt runs without waiting 2s backoff.
                delay(OFFLINE_SETTLE_MS)
                online.value = false
                delay(OFFLINE_SETTLE_MS)
                online.value = true
                delay(OFFLINE_SETTLE_MS)
                online.value = false
                delay(OFFLINE_SETTLE_MS)
                online.value = true
                assertTrue(terminalReached.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            } finally {
                run.cancelAndJoin()
                Timber.uproot(tree)
            }

            val offlineLog = logs.first { it.first.contains("ConnectException") }
            assertNull("expected offline error must not log stacktrace", offlineLog.second)
            assertTrue(offlineLog.first.contains("ENETUNREACH"))
            assertFalse(offlineLog.first.contains("\n"))

            val sslLog = logs.first { it.second is SSLHandshakeException }
            assertTrue(sslLog.first.contains("exchange server unreachable"))
        }

    @Test
    fun `wakeReconnect and networkReconnectSignal interrupt backoff and reconnect immediately`() = runBlocking {
        val closed = CountDownLatch(1)
        val firstFailed = CountDownLatch(1)
        val secondFailed = CountDownLatch(1)
        val attempt = AtomicInteger(0)
        val reconnectSignal = MutableStateFlow(0L)
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery { client.openAuthenticated(entry, any()) } answers {
            when (attempt.getAndIncrement()) {
                0 -> {
                    firstFailed.countDown()
                    throw ConnectException("background network blocked")
                }
                1 -> {
                    secondFailed.countDown()
                    throw ConnectException("background network still blocked")
                }
                else -> blockingSession(emptyList(), closed)
            }
        }
        val streams = ExchangeReceiverControlStreams(
            client = client,
            ioDispatcher = Dispatchers.IO,
            internetAvailable = MutableStateFlow(true),
            networkReconnectSignal = reconnectSignal,
        )
        val welcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_MS) {
                streams.events.first { it.envelope.type == DeviceExchangeEnvelope.TYPE_WELCOME }
            }
        }
        val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }
        try {
            assertTrue(firstFailed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            delay(OFFLINE_SETTLE_MS)
            assertEquals(1, attempt.get())

            streams.wakeReconnect()
            assertTrue(
                "wakeReconnect must interrupt backoff immediately",
                secondFailed.await(WAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS),
            )
            delay(OFFLINE_SETTLE_MS)
            assertEquals(2, attempt.get())

            reconnectSignal.value = 1L
            val received = withTimeout(WAKE_TIMEOUT_MS) { welcome.await() }
            assertEquals(DeviceExchangeEnvelope.TYPE_WELCOME, received.envelope.type)
        } finally {
            run.cancelAndJoin()
            closed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `proposes foreground keepalive and sends bye when entries become empty`() = runBlocking {
        val closed = CountDownLatch(1)
        val session = blockingSession(emptyList(), closed)
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery {
            client.openAuthenticated(entry, ExchangeKeepalivePacer.FOREGROUND_PROPOSED_SECONDS)
        } returns session
        val streams = ExchangeReceiverControlStreams(client, Dispatchers.IO)
        val entries = MutableStateFlow(listOf(entry))

        val welcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_MS) {
                streams.events.first { it.envelope.type == DeviceExchangeEnvelope.TYPE_WELCOME }
            }
        }
        val run = launch(Dispatchers.IO) { streams.run(entries) }
        try {
            assertEquals(DeviceExchangeEnvelope.TYPE_WELCOME, welcome.await().envelope.type)
            coVerify(exactly = 1) {
                client.openAuthenticated(entry, ExchangeKeepalivePacer.FOREGROUND_PROPOSED_SECONDS)
            }

            entries.value = emptyList()
            assertTrue(closed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            verify { session.send(match { it.type == DeviceExchangeEnvelope.TYPE_BYE }) }
        } finally {
            run.cancelAndJoin()
        }
    }

    @Test
    fun `sends initial keepalive immediately after welcome before first keepalive interval`() = runBlocking {
        val closed = CountDownLatch(1)
        val session = blockingSession(emptyList(), closed)
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery { client.openAuthenticated(entry, any()) } returns session
        val streams = ExchangeReceiverControlStreams(client, Dispatchers.IO)

        val welcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_MS) {
                streams.events.first { it.envelope.type == DeviceExchangeEnvelope.TYPE_WELCOME }
            }
        }
        val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }
        try {
            assertEquals(DeviceExchangeEnvelope.TYPE_WELCOME, welcome.await().envelope.type)
            verify(exactly = 1) { session.send(match { it.type == DeviceExchangeEnvelope.TYPE_KEEPALIVE }) }
        } finally {
            run.cancelAndJoin()
            assertTrue(closed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `short-lived welcomed streams grow backoff while a stable stream resets it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var extraClockMs = 0L
        val openTimes = mutableListOf<Long>()
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery { client.openAuthenticated(entry, any()) } coAnswers {
            val attemptIndex = openTimes.size
            openTimes += currentTime
            if (attemptIndex == STABLE_RESET_CHECK_ATTEMPT) {
                throw DeviceExchangeNotEnrolledException()
            }
            val session = mockk<DeviceExchangeSession>(relaxed = true)
            every { session.welcome.keepaliveSeconds } returns null
            every { session.receive() } answers {
                if (attemptIndex == STABLE_SESSION_ATTEMPT) {
                    extraClockMs += ExchangeKeepalivePacer.STABLE_SESSION_MS
                }
                null
            }
            session
        }
        val streams = ExchangeReceiverControlStreams(
            client = client,
            ioDispatcher = dispatcher,
            clock = { currentTime + extraClockMs },
        )

        val run = launch(dispatcher) { streams.run(MutableStateFlow(listOf(entry))) }
        advanceUntilIdle()
        run.cancel()

        val pauses = openTimes.zipWithNext { earlier, later -> later - earlier }
        assertEquals(EXPECTED_BACKOFF_STEPS_MS.size, pauses.size)
        // Each pause carries a random jitter, so only its band around the schedule step is fixed.
        pauses.zip(EXPECTED_BACKOFF_STEPS_MS).forEach { (pause, step) ->
            val band = step * JITTER_LOW_PERCENT / PERCENT..step * JITTER_HIGH_PERCENT / PERCENT
            assertTrue("pauses $pauses, expected steps $EXPECTED_BACKOFF_STEPS_MS", pause in band)
        }
    }

    @Test
    fun `tunnelOwner skips opening a competing receiver control stream`() = runBlocking {
        val client = mockk<DeviceExchangeAccountClient>()
        val streams = ExchangeReceiverControlStreams(
            client = client,
            ioDispatcher = Dispatchers.IO,
            tunnelOwner = { id, devId -> id == entry.identity && devId == entry.deviceId },
        )

        val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }
        delay(OFFLINE_SETTLE_MS)
        coVerify(exactly = 0) { client.openAuthenticated(any(), any()) }
        run.cancelAndJoin()
    }

    @Test
    fun `relinquish closes active stream without sending bye`() = runBlocking {
        val closed = CountDownLatch(1)
        val session = blockingSession(emptyList(), closed)
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery { client.openAuthenticated(entry, any()) } returns session
        val streams = ExchangeReceiverControlStreams(client, Dispatchers.IO)

        val welcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_MS) {
                streams.events.first { it.envelope.type == DeviceExchangeEnvelope.TYPE_WELCOME }
            }
        }
        val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }
        try {
            assertEquals(DeviceExchangeEnvelope.TYPE_WELCOME, welcome.await().envelope.type)
            streams.relinquish(entry.identity, entry.deviceId)
            assertTrue(closed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            verify(exactly = 0) { session.send(match { it.type == DeviceExchangeEnvelope.TYPE_BYE }) }
        } finally {
            run.cancelAndJoin()
        }
    }

    @Test
    fun `reserveLend closes own stream without bye and cancelLend allows reconnect`() = runBlocking {
        val firstClosed = CountDownLatch(1)
        val secondClosed = CountDownLatch(1)
        val firstSession = blockingSession(emptyList(), firstClosed)
        val secondSession = blockingSession(emptyList(), secondClosed)
        val attempt = AtomicInteger(0)
        val client = mockk<DeviceExchangeAccountClient>()
        coEvery { client.openAuthenticated(entry, any()) } answers {
            if (attempt.getAndIncrement() == 0) firstSession else secondSession
        }
        val streams = ExchangeReceiverControlStreams(client, Dispatchers.IO)

        val firstWelcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_MS) {
                streams.events.first { it.envelope.type == DeviceExchangeEnvelope.TYPE_WELCOME }
            }
        }
        val run = launch(Dispatchers.IO) { streams.run(MutableStateFlow(listOf(entry))) }
        try {
            assertEquals(DeviceExchangeEnvelope.TYPE_WELCOME, firstWelcome.await().envelope.type)
            streams.reserveLend(entry.identity)
            assertTrue(firstClosed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            verify(exactly = 0) { firstSession.send(match { it.type == DeviceExchangeEnvelope.TYPE_BYE }) }

            val secondWelcome = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(TIMEOUT_MS) {
                    streams.events.first { it.envelope.type == DeviceExchangeEnvelope.TYPE_WELCOME }
                }
            }
            streams.cancelLend(entry.identity)
            assertEquals(DeviceExchangeEnvelope.TYPE_WELCOME, secondWelcome.await().envelope.type)
        } finally {
            run.cancelAndJoin()
            secondClosed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    // Hands out [envelopes], then blocks the read the way a socket does until the session is closed.
    private fun blockingSession(
        envelopes: List<DeviceExchangeEnvelope>,
        closed: CountDownLatch,
    ): DeviceExchangeSession {
        val session = mockk<DeviceExchangeSession>(relaxed = true)
        val queue = ArrayDeque(envelopes)
        every { session.welcome.keepaliveSeconds } returns null
        every { session.receive() } answers {
            queue.removeFirstOrNull() ?: run {
                closed.await()
                null
            }
        }
        every { session.close() } answers { closed.countDown() }
        return session
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val WAKE_TIMEOUT_MS = 1_000L
        const val OFFLINE_SETTLE_MS = 150L
        const val STABLE_SESSION_ATTEMPT = 3
        const val STABLE_RESET_CHECK_ATTEMPT = 4
        const val JITTER_LOW_PERCENT = 80L
        const val JITTER_HIGH_PERCENT = 120L
        const val PERCENT = 100L

        // DEVICE-EXCHANGE section 65: three growing steps, then the stable session starts the schedule over.
        val EXPECTED_BACKOFF_STEPS_MS = listOf(1_000L, 2_000L, 4_000L, 1_000L)
    }
}
