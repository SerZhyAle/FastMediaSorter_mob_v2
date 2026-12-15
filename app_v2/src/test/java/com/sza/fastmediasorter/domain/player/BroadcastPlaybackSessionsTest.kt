package com.sza.fastmediasorter.domain.player

import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointCodec
import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointDto
import com.sza.fastmediasorter.data.broadcast.BroadcastSealDto
import com.sza.fastmediasorter.data.broadcast.KeystoreBroadcastSecretBox
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.testing.fakes.FakeBroadcastSecretBox
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BroadcastPlaybackSessionsTest {

    @Test
    fun aRegisteredAddress_findsItsRowUntilCleared() {
        val source = row("row-a", listOf(lan()))

        BroadcastPlaybackSessions.register(PLAYED, source)

        assertEquals("row-a", BroadcastPlaybackSessions.forUrl(PLAYED)?.source?.id)
        BroadcastPlaybackSessions.clear(PLAYED)
        assertNull(BroadcastPlaybackSessions.forUrl(PLAYED))
    }

    @Test
    fun anEndedRecord_isReadOnce() {
        BroadcastPlaybackSessions.markEndedInService(row("row-e", null))

        assertEquals("row-e", BroadcastPlaybackSessions.consumeEndedInService()?.id)
        assertNull(BroadcastPlaybackSessions.consumeEndedInService())
    }

    @Test
    fun aNewStartOfTheSameRow_dropsTheEndedRecord_anotherRowKeepsIt() {
        BroadcastPlaybackSessions.markEndedInService(row("row-e", null))
        BroadcastPlaybackSessions.register("$PLAYED/other", row("row-o", null))
        assertNotNull(BroadcastPlaybackSessions.consumeEndedInService())

        BroadcastPlaybackSessions.markEndedInService(row("row-e", null))
        BroadcastPlaybackSessions.register("$PLAYED/again", row("row-e", null))
        assertNull(BroadcastPlaybackSessions.consumeEndedInService())
    }

    @Test
    fun theBroadcastId_comesFromTheRelayTheTunnelOrALiveRowId() {
        BroadcastPlaybackSessions.register("$PLAYED/relay", row("r", listOf(lan(), relay())))
        BroadcastPlaybackSessions.register("$PLAYED/tunnel", row("t", listOf(tunnel())))
        BroadcastPlaybackSessions.register("$PLAYED/live", row("live:$LIVE_ID", null))
        BroadcastPlaybackSessions.register("$PLAYED/lan", row("l", listOf(lan())))

        assertEquals(BROADCAST_ID, BroadcastPlaybackSessions.forUrl("$PLAYED/relay")?.broadcastId)
        assertEquals(BROADCAST_ID, BroadcastPlaybackSessions.forUrl("$PLAYED/tunnel")?.broadcastId)
        assertEquals(LIVE_ID, BroadcastPlaybackSessions.forUrl("$PLAYED/live")?.broadcastId)
        assertNull(BroadcastPlaybackSessions.forUrl("$PLAYED/lan")?.broadcastId)
    }

    @Test
    fun aSealedRow_namesItsBroadcast_withoutOpeningTheBox() {
        val box = FakeBroadcastSecretBox()
        val clear = BroadcastEndpointCodec.encode(listOf(relay()))
        val sealed = BroadcastEndpointCodec.protect(clear, box) as BroadcastEndpointCodec.Protection.Protected
        val opensAfterSealing = box.opens
        box.loseKey()
        BroadcastEndpointCodec.secretBox = box
        try {
            BroadcastPlaybackSessions.register(
                "$PLAYED/sealed",
                row("s", null).copy(broadcastEndpoints = sealed.value),
            )
        } finally {
            BroadcastEndpointCodec.secretBox = KeystoreBroadcastSecretBox
        }

        assertEquals(BROADCAST_ID, BroadcastPlaybackSessions.forUrl("$PLAYED/sealed")?.broadcastId)
        assertEquals(opensAfterSealing, box.opens)
    }

    @Test
    fun theOldestSession_isEvictedPastTheBound() {
        repeat(EVICTION_PROBE) { BroadcastPlaybackSessions.register("$PLAYED/$it", row("row-$it", null)) }

        assertNull(BroadcastPlaybackSessions.forUrl("$PLAYED/0"))
        assertNotNull(BroadcastPlaybackSessions.forUrl("$PLAYED/${EVICTION_PROBE - 1}"))
    }

    @Test
    fun removeBySourceId_clearsMatchingSessionsAndNotifiesObservers() = runTest {
        val removedRow = row("row-del", listOf(relay()))
        val keptRow = row("row-keep", listOf(lan()))
        val urlA = "$PLAYED/del-1"
        val urlB = "$PLAYED/del-2"
        val keptUrl = "$PLAYED/keep-1"
        BroadcastPlaybackSessions.register(urlA, removedRow)
        BroadcastPlaybackSessions.register(urlB, removedRow)
        BroadcastPlaybackSessions.register(keptUrl, keptRow)
        BroadcastPlaybackSessions.markLeftToService(urlA)
        BroadcastPlaybackSessions.markEndedInService(removedRow)

        val emitted = async(UnconfinedTestDispatcher(testScheduler)) {
            BroadcastPlaybackSessions.removedSessions.first()
        }
        val removedUrls = BroadcastPlaybackSessions.removeBySourceId("row-del")
        val event = emitted.await()

        assertEquals(setOf(urlA, urlB), removedUrls)
        assertEquals("row-del", event.sourceId)
        assertEquals(setOf(urlA, urlB), event.playedUrls)
        assertNull(BroadcastPlaybackSessions.forUrl(urlA))
        assertNull(BroadcastPlaybackSessions.forUrl(urlB))
        assertFalse(BroadcastPlaybackSessions.isLeftToService(urlA))
        assertNull(BroadcastPlaybackSessions.consumeEndedInService())
        assertEquals("row-keep", BroadcastPlaybackSessions.forUrl(keptUrl)?.source?.id)
        BroadcastPlaybackSessions.clear(keptUrl)
    }

    private fun lan() = BroadcastEndpointDto(url = "rtsp://192.168.1.20:8554/", transport = "RTSP")

    private fun relay() = BroadcastEndpointDto(url = RELAY_URL, transport = "RELAY", seal = BroadcastSealDto(key = KEY))

    private fun tunnel() = BroadcastEndpointDto(
        url = "fmsx://exchange.example.org:8443/b/$BROADCAST_ID/rtsp",
        transport = "TUNNEL",
        inner = "rtsp://192.168.1.20:8554/",
        seal = BroadcastSealDto(pin = PIN),
    )

    private fun row(id: String, endpoints: List<BroadcastEndpointDto>?) = StreamSourceEntity(
        id = id,
        url = "rtsp://192.168.1.20:8554/",
        title = "Broadcast",
        mediaKind = "RTSP",
        sourceOrigin = "MANUAL",
        sortIndex = 0,
        addedAt = 0,
        broadcastEndpoints = BroadcastEndpointCodec.encode(endpoints),
    )

    private companion object {
        const val KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        const val PIN = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        const val PLAYED = "http://127.0.0.1:40001/v2/b/x/stream"
        const val BROADCAST_ID = "Zm9vYmFyYmF6cXV4MTIzNA"
        const val LIVE_ID = "bGl2ZWlk"
        const val RELAY_URL = "https://exchange.example.org:8443/v2/b/$BROADCAST_ID/stream"
        const val EVICTION_PROBE = 9
    }
}
