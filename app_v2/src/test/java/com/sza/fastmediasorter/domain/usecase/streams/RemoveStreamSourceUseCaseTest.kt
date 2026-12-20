package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointCodec
import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointDto
import com.sza.fastmediasorter.data.broadcast.BroadcastSealDto
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastLoopbackBridges
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.domain.repository.BroadcastPasswordStore
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNull
import org.junit.Test

class RemoveStreamSourceUseCaseTest {

    @Test
    fun removingAChannelAlsoClearsItsStoredPassword() = runTest {
        val repository = mockk<StreamSourceRepository>(relaxed = true)
        val passwords = mockk<BroadcastPasswordStore>(relaxed = true)
        val bridges = mockk<BroadcastLoopbackBridges>(relaxed = true)
        val source = mockk<StreamSourceEntity>(relaxed = true)
        every { source.id } returns STREAM_ID
        every { source.broadcastEndpoints } returns null

        RemoveStreamSourceUseCase(repository, passwords, bridges)(source)

        coVerifyOrder {
            repository.remove(source)
            passwords.remove(STREAM_ID)
        }
    }

    @Test
    fun removingABroadcastClosesItsLoopbackBridgesAndClearsItsSession() = runTest {
        val repository = mockk<StreamSourceRepository>(relaxed = true)
        val passwords = mockk<BroadcastPasswordStore>(relaxed = true)
        val bridges = mockk<BroadcastLoopbackBridges>(relaxed = true)
        val endpoints = BroadcastEndpointCodec.encode(
            listOf(
                BroadcastEndpointDto(
                    url = "https://exchange.example.org:24500/v2/b/$BROADCAST_ID/stream",
                    transport = "RELAY",
                    // S4912 reads the broadcast id from sealed exchange endpoints only.
                    seal = BroadcastSealDto(),
                ),
            ),
        )
        val source = StreamSourceEntity(
            id = STREAM_ID,
            url = "https://exchange.example.org:24500/v2/b/$BROADCAST_ID/stream",
            title = "PC Broadcast",
            mediaKind = "VIDEO",
            sourceOrigin = "MANUAL",
            sortIndex = 0,
            addedAt = 0,
            broadcastEndpoints = endpoints,
        )
        BroadcastPlaybackSessions.register(LOOPBACK_URL, source)

        RemoveStreamSourceUseCase(repository, passwords, bridges)(source)

        assertNull(BroadcastPlaybackSessions.forUrl(LOOPBACK_URL))
        verify { bridges.closePort(LOOPBACK_PORT) }
        verify { bridges.closeByBroadcastId(BROADCAST_ID) }
    }

    private companion object {
        const val STREAM_ID = "stream-1"
        const val BROADCAST_ID = "b4219186"
        const val LOOPBACK_PORT = 41_234
        const val LOOPBACK_URL = "http://127.0.0.1:$LOOPBACK_PORT/v2/b/$BROADCAST_ID/stream"
    }
}
