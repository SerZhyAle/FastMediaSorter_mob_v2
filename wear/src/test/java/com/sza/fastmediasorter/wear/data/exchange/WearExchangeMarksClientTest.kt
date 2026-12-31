package com.sza.fastmediasorter.wear.data.exchange

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksWire
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRun
import com.sza.fastmediasorter.wear.domain.usecase.SyncWearStreamMarksUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** STREAM-MARKS-SYNC section 8 against the watch's frames, and when the watch sends none at all. */
class WearExchangeMarksClientTest {

    private val steps = requireNotNull(javaClass.getResource("/stream-marks/sza-stream-marks-v1/server.json"))
        .readText().let { JsonParser.parseString(it).asJsonObject.getAsJsonArray("steps") }
        .map { it.asJsonObject }

    @Test
    fun `the frames of the watch are written as the suite sends them`() {
        val sent = steps.filter { !it.get("closed").asBoolean }.map { it.getAsJsonObject("send") }

        sent.forEach { frame ->
            val type = frame.get("type").asString
            val written = WearExchangeEnvelope.of(type) {
                if (type == ExchangeMarksWire.TYPE_MARKS_LIST) {
                    ExchangeMarksWire.addListMembers(this, frame.get("since").asLong)
                } else {
                    ExchangeMarksWire.addPutMembers(this, frame.get("part").asInt, frame.getAsJsonObject("sealed"))
                }
            }
            assertEquals(ownMembers(frame), ownMembers(written.members))
        }
        assertTrue(sent.isNotEmpty())
    }

    @Test
    fun `no entry that is on collects nothing and opens no stream`() = runTest {
        val store = mockk<WearExchangeEntryStore> { coEvery { all() } returns listOf(entry(marksSync = false)) }
        val carriers = mockk<WearStreamMarksCarriers>()
        val run = mockk<StreamMarksSyncRun>()

        SyncWearStreamMarksUseCase(store, carriers, run)()

        verify(exactly = 0) { carriers.carrierOf(any()) }
    }

    @Test
    fun `a server without the feature gets no marks frame`() = runTest {
        val session = mockk<WearExchangeSession>(relaxed = true) {
            every { welcome } returns WearExchangeWelcome(null, null, listOf(WearExchangeEntry.FEATURE_SEALED))
        }
        val opener = mockk<WearExchangeSessionOpener> { coEvery { open(any(), any(), any(), any()) } returns session }
        val streams = mockk<WearExchangeControlStreams> { every { live } returns MutableStateFlow(emptyMap()) }
        val client = WearExchangeMarksClient(opener, mockk(), streams)

        val answer = client.withSession(entry(marksSync = true)) { it.deviceId }

        assertNull(answer.result)
        verify(exactly = 0) { session.send(any()) }
    }

    private fun entry(marksSync: Boolean) =
        WearExchangeEntry("server.example", 443, "login", "watch", pinnedCertificate = null, marksSync = marksSync)

    private fun ownMembers(json: JsonObject) =
        json.entrySet().filter { it.key != "type" && it.key != "schemaVersion" }.associate { it.key to it.value }
}
