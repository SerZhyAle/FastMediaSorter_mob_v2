package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.domain.usecase.streams.ResolveBroadcastPlaybackUseCase.Playback
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ResolvePlayerStreamUseCaseTest {
    private val getSource = mockk<GetStreamSourceByUrlUseCase>()
    private val resolve = mockk<ResolveBroadcastPlaybackUseCase>()
    private val useCase = ResolvePlayerStreamUseCase(getSource, resolve)
    private val source = StreamSourceEntity(
        id = "selected-row",
        url = STORED,
        title = "Broadcast",
        mediaKind = "VIDEO",
        sourceOrigin = "IMPORTED",
        sortIndex = 0,
        addedAt = 0L,
        broadcastEndpoints = "[]",
    )

    @After
    fun clearSession() {
        BroadcastPlaybackSessions.clear(PLAYED)
        BroadcastPlaybackSessions.clear(LOOPBACK_NEW)
    }

    @Test
    fun plainAndAdHocUrlsPassThroughWithoutResolution() = runTest {
        coEvery { getSource(STORED) } returns null
        assertEquals(Playback.Playable(STORED), useCase(STORED))
        coEvery { getSource(STORED) } returns source.copy(broadcastEndpoints = null)
        assertEquals(Playback.Playable(STORED), useCase(STORED))
        coVerify(exactly = 0) { resolve(any(), any(), any()) }
    }

    @Test
    fun exchangeUrlWithoutDescriptorDoesNotPlayInClear() = runTest {
        val relay = "https://exchange.example.org/v2/b/id/stream"
        coEvery { getSource(relay) } returns null
        assertEquals(Playback.Unreachable, useCase(relay))
        coEvery { getSource(relay) } returns source.copy(url = relay, broadcastEndpoints = null)
        assertEquals(Playback.Unreachable, useCase(relay))
    }

    @Test
    fun everySelectionResolvesTheStoredEndpointsAndRegistersThePlayedSession() = runTest {
        coEvery { getSource(STORED) } returns source
        coEvery { resolve(STORED, source.broadcastEndpoints, source.id) } returns Playback.Playable(PLAYED, 2_000L)
        assertEquals(Playback.Playable(PLAYED, 2_000L), useCase(STORED))
        assertSame(source, BroadcastPlaybackSessions.forUrl(PLAYED)?.source)
        assertEquals(2_000L, BroadcastPlaybackSessions.forUrl(PLAYED)?.targetLatencyMs)
        assertEquals(Playback.Playable(PLAYED, 2_000L), useCase(STORED))
        coVerify(exactly = 2) { resolve(STORED, source.broadcastEndpoints, source.id) }
    }

    @Test
    fun resolutionFailuresAreReturnedWithoutStartingARawSession() = runTest {
        coEvery { getSource(STORED) } returns source
        val failures = listOf(
            Playback.TrustRefused("server"),
            Playback.Unreachable,
            Playback.NotStarted(Long.MAX_VALUE),
            Playback.Expired,
            Playback.Ended,
        )
        for (failure in failures) {
            coEvery { resolve(STORED, source.broadcastEndpoints, source.id) } returns failure
            assertEquals(failure, useCase(STORED))
            assertNull(BroadcastPlaybackSessions.forUrl(PLAYED))
            assertNull(BroadcastPlaybackSessions.forUrl(STORED))
        }
    }

    @Test
    fun cancelledSelectionCannotRegisterEvenIfTheResolverReturnsAfterCancellation() = runTest {
        coEvery { getSource(STORED) } returns source
        coEvery { resolve(STORED, source.broadcastEndpoints, source.id) } coAnswers {
            try {
                awaitCancellation()
            } catch (_: CancellationException) {
                Playback.Playable(PLAYED)
            }
        }
        val selection = launch { useCase(STORED) }
        runCurrent()
        selection.cancelAndJoin()
        assertNull(BroadcastPlaybackSessions.forUrl(PLAYED))
    }

    @Test
    fun liveTileWithoutSavedRowResolvesThroughRegisteredSession() = runTest {
        val liveSource = source.copy(
            id = "live:new-id",
            url = RELAY_NEW,
            sourceOrigin = "LIVE_BROADCAST",
        )
        BroadcastPlaybackSessions.register(LOOPBACK_NEW, liveSource)
        coEvery { getSource(LOOPBACK_NEW) } returns null
        coEvery { resolve(RELAY_NEW, liveSource.broadcastEndpoints, liveSource.id) } returns Playback.Playable(
            LOOPBACK_NEW,
        )

        assertEquals(Playback.Playable(LOOPBACK_NEW), useCase(LOOPBACK_NEW))
        assertSame(liveSource, BroadcastPlaybackSessions.forUrl(LOOPBACK_NEW)?.source)
    }

    @Test
    fun freshSavedRowResolvesFromCatalogAndFromRegisteredLoopbackSession() = runTest {
        val savedRow = source.copy(id = "saved-fresh", url = RELAY_NEW)
        coEvery { getSource(RELAY_NEW) } returns savedRow
        coEvery { resolve(RELAY_NEW, savedRow.broadcastEndpoints, savedRow.id) } returns Playback.Playable(
            LOOPBACK_NEW,
        )

        assertEquals(Playback.Playable(LOOPBACK_NEW), useCase(RELAY_NEW))

        coEvery { getSource(LOOPBACK_NEW) } returns null
        assertEquals(Playback.Playable(LOOPBACK_NEW), useCase(LOOPBACK_NEW))
        coVerify(exactly = 2) { resolve(RELAY_NEW, savedRow.broadcastEndpoints, savedRow.id) }
    }

    @Test
    fun priorBroadcastSavedRowDoesNotBlockNewBroadcastSessionOfSameDevice() = runTest {
        val oldSavedRow = source.copy(id = "saved-old", url = RELAY_OLD)
        val newLiveSource = source.copy(
            id = "live:new-id",
            url = RELAY_NEW,
            sourceOrigin = "LIVE_BROADCAST",
        )
        BroadcastPlaybackSessions.register(LOOPBACK_NEW, newLiveSource)
        coEvery { getSource(LOOPBACK_NEW) } returns null
        coEvery { getSource(RELAY_OLD) } returns oldSavedRow
        coEvery { resolve(RELAY_NEW, newLiveSource.broadcastEndpoints, newLiveSource.id) } returns Playback.Playable(
            LOOPBACK_NEW,
        )
        coEvery { resolve(RELAY_OLD, oldSavedRow.broadcastEndpoints, oldSavedRow.id) } returns Playback.Unreachable

        assertEquals(Playback.Playable(LOOPBACK_NEW), useCase(LOOPBACK_NEW))
        assertEquals(Playback.Unreachable, useCase(RELAY_OLD))
    }

    private companion object {
        const val STORED = "rtsp://192.0.2.1:8554/live"
        const val PLAYED = "http://127.0.0.1:12345/selected-broadcast"
        const val RELAY_OLD = "https://exchange.example.org/v2/b/old-id/stream"
        const val RELAY_NEW = "https://exchange.example.org/v2/b/new-id/stream"
        const val LOOPBACK_NEW = "http://127.0.0.1:23456/v2/b/new-id/stream"
    }
}
