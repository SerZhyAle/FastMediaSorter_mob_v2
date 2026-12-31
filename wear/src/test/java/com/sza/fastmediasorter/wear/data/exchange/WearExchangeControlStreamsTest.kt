package com.sza.fastmediasorter.wear.data.exchange

import com.sza.fastmediasorter.wear.data.network.FakeWearExchangeEntryStore
import com.sza.fastmediasorter.wear.domain.model.WearExchangeMessage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies watch control streams send an immediate keepalive after welcome and back off on short-lived drops. */
@OptIn(ExperimentalCoroutinesApi::class)
class WearExchangeControlStreamsTest {

    private val entry = WearExchangeEntry(
        host = "exchange.example",
        port = 8443,
        login = "owner",
        deviceId = "AAAAAAAAAAAAAAAAAAAAAA",
        pinnedCertificate = null,
    )

    @Test
    fun `sends initial keepalive immediately after welcome before first keepalive interval`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sentAtMs = mutableListOf<Long>()
        val session = mockk<WearExchangeSession>(relaxed = true)
        every { session.welcome } returns WearExchangeWelcome(
            publicEndpoint = null,
            keepaliveSeconds = WearExchangeKeepalive.KEEPALIVE_SECONDS,
            features = emptyList(),
        )
        every { session.send(any()) } answers {
            sentAtMs += currentTime
        }
        every { session.receive() } returns null

        var attempt = 0
        val opener = mockk<WearExchangeSessionOpener>()
        coEvery { opener.open(entry, any(), any(), any()) } coAnswers {
            if (attempt++ == 0) session else throw WearExchangeNotEnrolledException()
        }

        val streams = WearExchangeControlStreams(
            store = FakeWearExchangeEntryStore(entry),
            opener = opener,
            ioDispatcher = dispatcher,
            clock = { currentTime },
        )

        val run = launch(dispatcher) { streams.run(MutableStateFlow(true)) }
        runCurrent()
        assertEquals(listOf(0L), sentAtMs)
        verify(exactly = 1) { session.send(match { it.type == WearExchangeEnvelope.TYPE_KEEPALIVE }) }
        advanceUntilIdle()
        run.cancel()
    }

    @Test
    fun `short-lived welcomed streams grow backoff while a stable stream resets it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var extraClockMs = 0L
        val openTimes = mutableListOf<Long>()
        val opener = mockk<WearExchangeSessionOpener>()
        coEvery { opener.open(entry, any(), any(), any()) } coAnswers {
            val attemptIndex = openTimes.size
            openTimes += currentTime
            if (attemptIndex == STABLE_RESET_CHECK_ATTEMPT) {
                throw WearExchangeNotEnrolledException()
            }
            val session = mockk<WearExchangeSession>(relaxed = true)
            every { session.welcome } returns WearExchangeWelcome(
                publicEndpoint = null,
                keepaliveSeconds = WearExchangeKeepalive.KEEPALIVE_SECONDS,
                features = emptyList(),
            )
            every { session.receive() } answers {
                if (attemptIndex == STABLE_SESSION_ATTEMPT) {
                    extraClockMs += WearExchangeKeepalive.STABLE_SESSION_MS
                }
                null
            }
            session
        }

        val streams = WearExchangeControlStreams(
            store = FakeWearExchangeEntryStore(entry),
            opener = opener,
            ioDispatcher = dispatcher,
            clock = { currentTime + extraClockMs },
            newBackoff = { WearExchangeReconnectBackoff { NO_JITTER } },
        )

        val run = launch(dispatcher) { streams.run(MutableStateFlow(true)) }
        advanceUntilIdle()
        run.cancel()

        assertEquals(EXPECTED_BACKOFF_OPEN_TIMES_MS, openTimes)
    }

    @Test
    fun `revoked entry reconnects and clears failure when re-enrolled with the same device id`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val initialEntry = entry.copy(outgoing = true)
        val store = TokenEntryStore(initialEntry, OLD_TOKEN)
        val openedTokens = mutableListOf<String?>()
        val openedDeviceIds = mutableListOf<String>()
        var liveDuringServe: WearExchangeLiveStream? = null
        var failuresDuringServe: Map<String, WearExchangeMessage>? = null
        lateinit var streams: WearExchangeControlStreams

        val opener = mockk<WearExchangeSessionOpener>()
        coEvery { opener.open(any(), any(), any(), any()) } coAnswers {
            val requested = firstArg<WearExchangeEntry>()
            val token = store.token(requested.identity)
            openedTokens += token
            openedDeviceIds += requested.deviceId
            if (token == OLD_TOKEN) {
                throw WearExchangeRefusedException("device-revoked")
            }
            val session = mockk<WearExchangeSession>(relaxed = true)
            every { session.welcome } returns WearExchangeWelcome(
                publicEndpoint = null,
                keepaliveSeconds = WearExchangeKeepalive.KEEPALIVE_SECONDS,
                features = emptyList(),
            )
            every { session.receive() } answers {
                liveDuringServe = streams.live.value[requested.identity]
                failuresDuringServe = streams.failures.value
                null
            }
            session
        }

        streams = WearExchangeControlStreams(
            store = store,
            opener = opener,
            ioDispatcher = dispatcher,
            clock = { currentTime },
        )

        val run = launch(dispatcher) { streams.run(MutableStateFlow(true)) }
        runCurrent()

        assertEquals(WearExchangeMessage.DEVICE_REVOKED, streams.failures.value[initialEntry.identity])
        assertTrue(streams.live.value.isEmpty())
        assertEquals(listOf(OLD_TOKEN), openedTokens)

        val accountClient = mockk<WearExchangeAccountClient>()
        every { accountClient.enroll(any(), PAIRING_CODE, any(), any()) } returns
            WearExchangeEnrollResult.Enrolled(NEW_TOKEN)
        val repository = WearExchangeAccountRepository(
            client = accountClient,
            store = store,
            profile = WearExchangeDeviceProfile("SM-L310", "2.61"),
            e2e = FakeWearExchangeE2eStore(),
            streams = streams,
            circleStore = mockk(relaxed = true) { coEvery { existing(any()) } returns null },
        )

        val enrolled = repository.enroll(
            WearExchangeJoin(
                host = initialEntry.host,
                port = initialEntry.port,
                login = initialEntry.login,
                pinnedCertificate = initialEntry.pinnedCertificate,
                pairingCode = PAIRING_CODE,
            ),
        )

        assertTrue(enrolled is WearExchangeEnrollResult.Enrolled)
        assertEquals(initialEntry.deviceId, (enrolled as WearExchangeEnrollResult.Enrolled).deviceId)
        assertNull(streams.failures.value[initialEntry.identity])

        runCurrent()

        // enroll() runs on the real IO dispatcher, and runTest moves the virtual clock while it waits: the served
        // stream may already have ended and reconnected with the same token, so only the first two opens are fixed.
        assertEquals(listOf(OLD_TOKEN, NEW_TOKEN), openedTokens.take(2))
        assertEquals(setOf(NEW_TOKEN), openedTokens.drop(1).toSet())
        assertEquals(setOf(initialEntry.deviceId), openedDeviceIds.toSet())
        assertEquals(initialEntry.identity, liveDuringServe?.identity)
        assertEquals(emptyMap<String, WearExchangeMessage>(), failuresDuringServe)
        run.cancel()
    }

    @Test
    fun `removing an entry clears its recorded failure`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = FakeWearExchangeEntryStore(entry)
        val opener = mockk<WearExchangeSessionOpener>()
        coEvery { opener.open(entry, any(), any(), any()) } throws WearExchangeRefusedException("device-revoked")

        val streams = WearExchangeControlStreams(
            store = store,
            opener = opener,
            ioDispatcher = dispatcher,
            clock = { currentTime },
        )

        val run = launch(dispatcher) { streams.run(MutableStateFlow(true)) }
        runCurrent()
        assertEquals(WearExchangeMessage.DEVICE_REVOKED, streams.failures.value[entry.identity])

        store.remove(entry.identity)
        runCurrent()
        assertTrue(streams.failures.value.isEmpty())
        run.cancel()
    }

    private class TokenEntryStore(
        initial: WearExchangeEntry,
        initialToken: String,
    ) : WearExchangeEntryStore {
        private val held = MutableStateFlow(listOf(initial))
        private val tokens = mutableMapOf(initial.identity to initialToken)

        override val entries: Flow<List<WearExchangeEntry>> = held

        override suspend fun all(): List<WearExchangeEntry> = held.value

        override suspend fun put(entry: WearExchangeEntry) {
            val index = held.value.indexOfFirst { it.identity == entry.identity }
            val next = if (index < 0) held.value + entry else held.value.toMutableList().apply { set(index, entry) }
            held.value = WearExchangeOutgoingRule.normalize(next)
        }

        override suspend fun remove(identity: String) {
            held.value = WearExchangeOutgoingRule.normalize(held.value.filterNot { it.identity == identity })
        }

        override suspend fun setOutgoing(identity: String) = Unit

        override suspend fun token(identity: String): String? = tokens[identity]

        override suspend fun saveToken(identity: String, token: String): Boolean {
            tokens[identity] = token
            return true
        }

        override suspend fun forgetToken(identity: String) {
            tokens.remove(identity)
        }
    }

    private companion object {
        const val STABLE_SESSION_ATTEMPT = 3
        const val STABLE_RESET_CHECK_ATTEMPT = 4
        const val OLD_TOKEN = "revoked-token"
        const val NEW_TOKEN = "re-enrolled-token"
        const val PAIRING_CODE = "7KQ2M9XA"
        const val NO_JITTER = 1.0
        val EXPECTED_BACKOFF_OPEN_TIMES_MS = listOf(0L, 1_000L, 3_000L, 7_000L, 8_000L)
    }
}
