package com.sza.fastmediasorter.domain.streams.marks

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StreamMarksRecordFileTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "stream-marks.json") }
    private val store get() = StreamMarksRecordFile({ file }, Dispatchers.Unconfined)

    @Test
    fun aRecordReadsBackAsItWasWritten() = runTest {
        val written = known(store.read())

        assertTrue(store.commit(written))

        assertEquals(written, store.read())
    }

    @Test
    fun theFirstReadKeepsTheInstallationIdForASyncThatFailsLater() = runTest {
        assertEquals(store.read().installId, store.read().installId)
    }

    @Test
    fun forgettingKeepsTheInstallationAndNothingElse() = runTest {
        val store = store
        val written = known(store.read())
        store.commit(written)

        store.forget()

        val record = store.read()
        assertEquals(written.installId, record.installId)
        assertEquals(StreamMarksState.EMPTY, record.state)
        assertNull(record.shown)
        assertTrue(record.accounts.isEmpty())
    }

    @Test
    fun aSyncThatStartedBeforeAWipeCannotBringTheOldMarksBack() = runTest {
        val store = store
        val before = known(store.read())

        store.forget()

        assertFalse(store.commit(before))
        assertEquals(StreamMarksState.EMPTY, store.read().state)
    }

    @Test
    fun aDamagedFileReadsAsForgotten() = runTest {
        store.commit(known(store.read()))
        file.writeText("{\"installId\":")

        val record = store.read()

        assertNull(record.shown)
        assertEquals(StreamMarksState.EMPTY, record.state)
    }

    private fun known(record: StreamMarksSyncRecord): StreamMarksSyncRecord {
        val pin = MarkRegister(on = true, at = 5, by = record.installId)
        val details = ChannelDetails(ADDRESS, "One", "audio")
        val identity = StreamMarkAddress.identityOf(ADDRESS)
        return record.copy(
            state = StreamMarksState(
                channels = mapOf(identity to MarkedChannel.of(StreamMark.PIN, pin, details)),
                order = PinOrder(at = 6, by = record.installId, ids = listOf(StreamMarkAddress.idOf(identity))),
            ),
            shown = ShownMarks(pins = listOf(ADDRESS), favorites = emptyList()),
            accounts = mapOf(
                "exchange:1" to MarksAccountCursor(revision = 7, published = "p", recipients = "r", parts = 2)
            ),
        )
    }

    private companion object {
        const val ADDRESS = "https://one.example/live"
    }
}
