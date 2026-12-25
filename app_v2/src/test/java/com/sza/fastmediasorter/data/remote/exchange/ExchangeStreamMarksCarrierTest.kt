package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.domain.streams.marks.ChannelDetails
import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksSession
import com.sza.fastmediasorter.domain.streams.marks.ExchangeStreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.MarkRegister
import com.sza.fastmediasorter.domain.streams.marks.MarkedChannel
import com.sza.fastmediasorter.domain.streams.marks.MarksAccountCursor
import com.sza.fastmediasorter.domain.streams.marks.MarksChanges
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksPublication
import com.sza.fastmediasorter.domain.streams.marks.MarksRecord
import com.sza.fastmediasorter.domain.streams.marks.StreamMark
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksState
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRecord
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksWriter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rules 32 and 34 to 36 of STREAM-MARKS-SYNC over a store kept in memory. */
class ExchangeStreamMarksCarrierTest {

    private val server = Server()
    private val carrier = ExchangeStreamMarksCarrier(server, KEY)
    private val writer = StreamMarksWriter(INSTALL, "fms-android")

    @Test
    fun unchangedContentIsSealedAgainOnlyForOtherRecipients() = runTest {
        val first = publish(stateOf(1), cursor = null)

        publish(stateOf(1), first.cursor)
        assertEquals(1, server.puts)

        server.recipients = "phone,watch"
        publish(stateOf(1), first.cursor)
        assertEquals(2, server.puts)
    }

    @Test
    fun aServerThatCameBackFromAnOlderCopyIsReadFromTheStartAndGetsTheDocumentAgain() = runTest {
        val first = publish(stateOf(1), cursor = null)
        server.records.clear()
        server.revision = 0

        val again = publish(stateOf(1), first.cursor)

        assertEquals(listOf(0L, 1L, 0L), server.asked)
        assertEquals(1, server.records.size)
        assertEquals(1L, again.cursor.revision)
    }

    @Test
    fun aDocumentThatGotShorterDeletesTheOtherParts() = runTest {
        val long = publish(stateOf(MANY), cursor = null)
        assertTrue(long.cursor.parts > 1)

        val short = publish(stateOf(1), long.cursor)

        assertEquals(1, short.cursor.parts)
        assertEquals(setOf(0), server.records.keys)
    }

    @Test
    fun aRefusedPutLeavesTheDeviceReadingAndIsTriedAgain() = runTest {
        server.refusal = "limit-reached"
        val refused = publish(stateOf(1), cursor = null)
        server.refusal = null

        assertEquals(MarksFailure.STORAGE_FULL, refused.refusal)
        assertEquals(null, publish(stateOf(1), refused.cursor).refusal)
        assertEquals(1, server.records.size)
    }

    private suspend fun publish(state: StreamMarksState, cursor: MarksAccountCursor?): MarksPublication {
        val accounts = cursor?.let { mapOf(KEY to it) }.orEmpty()
        val inbox = carrier.read(StreamMarksSyncRecord(INSTALL, accounts = accounts)) { false }
        return inbox.publish(state, writer)
    }

    private fun stateOf(size: Int) = StreamMarksState(
        channels = (1..size).associate { number ->
            val url = "https://channel-$number.example/live"
            val pin = MarkRegister(on = true, at = number.toLong(), by = INSTALL)
            StreamMarkAddress.identityOf(url) to
                MarkedChannel.of(StreamMark.PIN, pin, ChannelDetails(url, "Channel $number", "audio"))
        },
        order = null,
    )

    /** One device's records by part; the boxes are the documents themselves. */
    private class Server : DeviceExchangeMarksSessions, ExchangeMarksSession {
        val records = sortedMapOf<Int, Pair<Long, ByteArray>>()
        val asked = mutableListOf<Long>()
        var revision = 0L
        var puts = 0
        var refusal: String? = null

        override val deviceId = "phone"
        override var recipients = "phone"

        override suspend fun <T : Any> use(block: suspend (ExchangeMarksSession) -> T): T = block(this)

        override suspend fun list(since: Long): MarksChanges {
            asked += since
            val news = records.filterValues { it.first > since }
                .map { (part, stored) -> MarksRecord(deviceId, part, stored.first, sealed = null) }
            return MarksChanges(revision, now = 1L, records = news, more = false)
        }

        override suspend fun put(part: Int, document: ByteArray): Long {
            refusal?.let { throw DeviceExchangeRefusedException(it) }
            puts++
            records[part] = ++revision to document
            return revision
        }

        override suspend fun delete(part: Int): Long {
            records.remove(part)
            return ++revision
        }

        override fun open(record: MarksRecord): ByteArray? = records[record.part]?.second
    }

    private companion object {
        const val KEY = "exchange:1"
        const val INSTALL = "00000000-0000-4000-8000-000000000001"
        const val MANY = 1_000
    }
}
