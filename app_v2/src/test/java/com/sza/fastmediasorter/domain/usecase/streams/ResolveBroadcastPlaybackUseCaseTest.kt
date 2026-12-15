package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointCodec
import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointDto
import com.sza.fastmediasorter.data.broadcast.BroadcastSealDto
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastEndpointProbe
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastEndpointProbe.ExchangeAnswer
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastLoopbackBridges
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnector
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTrust
import com.sza.fastmediasorter.domain.repository.BroadcastPendingStore
import com.sza.fastmediasorter.domain.usecase.streams.ResolveBroadcastPlaybackUseCase.Playback
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

class ResolveBroadcastPlaybackUseCaseTest {

    /** Answers by host: a trusted handshake, a pin mismatch, or no route. Records the pin each call carried. */
    private class FakeConnector(private val answers: Map<String, String>) : ExchangeConnector {
        val pins = mutableListOf<String?>()

        override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection {
            pins += (trust as ExchangeTrust.Verified).pinned
            return when (answers[host]) {
                TRUSTED -> ExchangeConnection(Socket(), PRESENTED)
                CHANGED -> throw ExchangeCertificateChangedException(trust.pinned.orEmpty(), PRESENTED)
                else -> throw IOException("no route")
            }
        }
    }

    private val lanServer = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val deadPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).run { localPort.also { close() } }

    @After
    fun tearDown() = lanServer.close()

    private fun useCase(connector: ExchangeConnector) = ResolveBroadcastPlaybackUseCase(
        BroadcastEndpointProbe(connector),
        BroadcastLoopbackBridges(connector),
        mockk(relaxed = true),
        pending,
        Dispatchers.Unconfined,
    )

    private val pending = FakePendingStore()

    private class FakePendingStore : BroadcastPendingStore {
        val rows = mutableMapOf<String, Long>()
        override suspend fun untilMs(streamId: String) = rows[streamId]
        override suspend fun put(streamId: String, untilMs: Long) {
            rows[streamId] = untilMs
        }
        override suspend fun clear(streamId: String) {
            rows.remove(streamId)
        }
    }

    private fun waitingUseCase(status: Int?): ResolveBroadcastPlaybackUseCase {
        val probe = mockk<BroadcastEndpointProbe>(relaxed = true)
        every { probe.relayStatus(any()) } returns status
        return ResolveBroadcastPlaybackUseCase(
            probe,
            mockk(relaxed = true),
            mockk(relaxed = true),
            pending,
            Dispatchers.Unconfined,
        )
    }

    @Test
    fun waitingRowWhoseRelayKnowsNoBroadcast_hasNotStarted() = runTest {
        pending.rows["row"] = FUTURE_MS
        val endpoints = BroadcastEndpointCodec.encode(listOf(relay(PIN)))

        val playback = waitingUseCase(404)(RELAY_URL, endpoints, streamId = "row")

        assertEquals(Playback.NotStarted(FUTURE_MS), playback)
        assertEquals(FUTURE_MS, pending.rows["row"])
    }

    @Test
    fun waitingRowWhoseRelayAnswersGone_hasEndedAndForgetsTheWait() = runTest {
        pending.rows["row"] = FUTURE_MS
        val endpoints = BroadcastEndpointCodec.encode(listOf(relay(PIN)))

        val playback = waitingUseCase(HTTP_GONE)(RELAY_URL, endpoints, streamId = "row")

        assertEquals(Playback.Ended, playback)
        assertEquals(emptyMap<String, Long>(), pending.rows)
    }

    @Test
    fun waitingRowPastItsExpiry_expiresAndForgetsTheWait() = runTest {
        pending.rows["row"] = PAST_MS
        val endpoints = BroadcastEndpointCodec.encode(listOf(relay(PIN)))

        val playback = waitingUseCase(404)(RELAY_URL, endpoints, streamId = "row")

        assertEquals(Playback.Expired, playback)
        assertEquals(emptyMap<String, Long>(), pending.rows)
    }

    @Test
    fun aRowWithoutAList_playsItsUrlUntouched() = runTest {
        val outcome = useCase(FakeConnector(emptyMap()))(row(url = "http://192.0.2.5/x.aac", endpoints = null))

        assertEquals(Playback.Playable("http://192.0.2.5/x.aac"), outcome)
    }

    @Test
    fun anAnsweringLanEndpoint_winsOverTheExchange() = runTest {
        val lan = "http://127.0.0.1:${lanServer.localPort}/live-audio.aac"
        val connector = FakeConnector(mapOf(RELAY_HOST to TRUSTED))

        val outcome = useCase(connector)(row(lan, listOf(lan(lan), relay(pin = null), tunnel())))

        assertEquals(Playback.Playable(lan, targetLatencyMs = 1_000L), outcome)
        assertTrue("the exchange is never contacted while the LAN answers", connector.pins.isEmpty())
    }

    @Test
    fun aSilentLan_fallsToASealedRelayProxy() = runTest {
        val outcome = useCase(FakeConnector(mapOf(RELAY_HOST to TRUSTED)))(
            row(deadLan(), listOf(lan(deadLan()), relay(pin = null), tunnel()))
        )

        val playable = outcome as Playback.Playable
        assertTrue(playable.url.startsWith("http://127.0.0.1:"))
        assertEquals(2_000L, playable.targetLatencyMs)
    }

    @Test
    fun aPinnedRelay_playsThroughTheLoopbackProxyWithThePin() = runTest {
        val connector = FakeConnector(mapOf(RELAY_HOST to TRUSTED))

        val outcome = useCase(connector)(row(deadLan(), listOf(lan(deadLan()), relay(pin = PIN))))

        val url = (outcome as Playback.Playable).url
        assertTrue(url, url.matches(Regex("http://127\\.0\\.0\\.1:\\d+/v2/b/$BROADCAST_ID/stream")))
        // One handshake judges trust, one reads the relay's status line; both carry the descriptor's pin.
        assertEquals(listOf<String?>(PIN, PIN), connector.pins)
    }

    @Test
    fun aTunnel_playsInnerOnTheForwarderPort() = runTest {
        val outcome = useCase(FakeConnector(mapOf(RELAY_HOST to TRUSTED)))(
            row(deadLan(), listOf(lan(deadLan()), tunnel()))
        )

        val url = (outcome as Playback.Playable).url
        assertTrue(url, url.matches(Regex("rtsp://127\\.0\\.0\\.1:\\d+/live")))
    }

    @Test
    fun aPinMismatch_isATrustRefusalNamingTheServer() = runTest {
        val outcome = useCase(FakeConnector(mapOf(RELAY_HOST to CHANGED)))(
            row(deadLan(), listOf(lan(deadLan()), relay(pin = PIN), tunnel()))
        )

        assertEquals(Playback.TrustRefused("exchange.example.org:8443"), outcome)
    }

    @Test
    fun nothingAnswering_isUnreachable() = runTest {
        val outcome = useCase(FakeConnector(emptyMap()))(row(deadLan(), listOf(lan(deadLan()), relay(pin = PIN))))

        assertEquals(Playback.Unreachable, outcome)
    }

    @Test
    fun aSavedRowWhoseRelayKnowsNoBroadcast_isUnreachableAndNeverTriesTheTunnel() = runTest {
        val bridges = mockk<BroadcastLoopbackBridges>(relaxed = true)

        val outcome = savedUseCase(savedProbe(relayStatus = 404), bridges)(
            row(deadLan(), listOf(lan(deadLan()), relay(pin = null), tunnel()))
        )

        assertEquals(Playback.Unreachable, outcome)
        verify(exactly = 0) { bridges.tunnelPort(any()) }
    }

    @Test
    fun aSavedRowWhoseRelayAnswersGone_isUnreachableAndNeverTriesTheTunnel() = runTest {
        val bridges = mockk<BroadcastLoopbackBridges>(relaxed = true)

        val outcome = savedUseCase(savedProbe(relayStatus = HTTP_GONE), bridges)(
            row(deadLan(), listOf(lan(deadLan()), relay(pin = null), tunnel()))
        )

        assertEquals(Playback.Unreachable, outcome)
        verify(exactly = 0) { bridges.tunnelPort(any()) }
    }

    @Test
    fun aRelayThatDoesNotAnswerNotFound_isPlayedAsBefore() = runTest {
        for (status in listOf(200, 401, 503, null)) {
            val outcome = savedUseCase(savedProbe(relayStatus = status))(
                row(deadLan(), listOf(lan(deadLan()), relay(pin = null)))
            )

            assertTrue("relay status $status", (outcome as Playback.Playable).url.startsWith("http://127.0.0.1:"))
        }
    }

    @Test
    fun anAnsweringLan_winsWithoutAskingTheRelay() = runTest {
        val probe = savedProbe(relayStatus = 404, lanAnswers = true)

        val outcome = savedUseCase(probe)(row(deadLan(), listOf(lan(deadLan()), relay(pin = null), tunnel())))

        assertEquals(Playback.Playable(deadLan(), targetLatencyMs = 1_000L), outcome)
        verify(exactly = 0) { probe.relayStatus(any()) }
    }

    private fun savedProbe(relayStatus: Int?, lanAnswers: Boolean = false) = mockk<BroadcastEndpointProbe>().also {
        every { it.lanAnswers(any()) } returns lanAnswers
        every { it.exchangeAnswers(any(), any()) } returns ExchangeAnswer.TRUSTED
        every { it.relayStatus(any()) } returns relayStatus
    }

    private fun savedUseCase(
        probe: BroadcastEndpointProbe,
        bridges: BroadcastLoopbackBridges = mockk(relaxed = true),
    ) = ResolveBroadcastPlaybackUseCase(probe, bridges, mockk(relaxed = true), pending, Dispatchers.Unconfined)

    private suspend operator fun ResolveBroadcastPlaybackUseCase.invoke(row: StreamSourceEntity) =
        invoke(row.url, row.broadcastEndpoints)

    @Test
    fun theCaptionNamesTheExchangeServerOnly() {
        val stored = BroadcastEndpointCodec.encode(listOf(lan(deadLan()), relay(pin = null)))

        assertEquals("exchange.example.org:8443", ResolveBroadcastPlaybackUseCase.exchangeServerLabel(stored))
        val lanOnly = BroadcastEndpointCodec.encode(listOf(lan(deadLan())))
        assertEquals(null, ResolveBroadcastPlaybackUseCase.exchangeServerLabel(lanOnly))
    }

    private fun deadLan() = "http://127.0.0.1:$deadPort/live-audio.aac"

    private fun lan(url: String) = BroadcastEndpointDto(url = url, transport = "HTTP")

    private fun relay(pin: String?) = BroadcastEndpointDto(
        url = RELAY_URL,
        transport = "RELAY",
        certFingerprint = pin,
        seal = BroadcastSealDto(key = GROUP_KEY),
    )

    private fun tunnel() = BroadcastEndpointDto(
        url = "fmsx://$RELAY_HOST:8443/b/$BROADCAST_ID/rtsp",
        transport = "TUNNEL",
        inner = "rtsp://192.168.1.97:8554/live",
        seal = BroadcastSealDto(pin = PIN),
    )

    private fun row(url: String, endpoints: List<BroadcastEndpointDto>?) = StreamSourceEntity(
        id = "row",
        url = url,
        title = "Broadcast",
        mediaKind = "AUDIO",
        sourceOrigin = "MANUAL",
        sortIndex = 0,
        addedAt = 0,
        broadcastEndpoints = BroadcastEndpointCodec.encode(endpoints),
    )

    private companion object {
        const val GROUP_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        const val RELAY_HOST = "exchange.example.org"
        const val BROADCAST_ID = "Zm9vYmFyYmF6cXV4MTIzNA"
        const val RELAY_URL = "https://$RELAY_HOST:8443/v2/b/$BROADCAST_ID/stream"
        const val PIN = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        const val PRESENTED = "SHA256:presented"
        const val TRUSTED = "trusted"
        const val CHANGED = "changed"
        const val HTTP_GONE = 410
        const val FUTURE_MS = 4_070_908_800_000L
        const val PAST_MS = 978_307_200_000L
    }
}
