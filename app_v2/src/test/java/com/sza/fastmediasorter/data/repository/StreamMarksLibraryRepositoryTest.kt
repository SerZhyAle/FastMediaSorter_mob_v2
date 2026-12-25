package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.local.db.toStreamFavorite
import com.sza.fastmediasorter.domain.streams.marks.ChannelDetails
import com.sza.fastmediasorter.domain.streams.marks.MarkRegister
import com.sza.fastmediasorter.domain.streams.marks.MarkedChannel
import com.sza.fastmediasorter.domain.streams.marks.MarksAccountCursor
import com.sza.fastmediasorter.domain.streams.marks.MarksApplied
import com.sza.fastmediasorter.domain.streams.marks.MarksInbox
import com.sza.fastmediasorter.domain.streams.marks.MarksPublication
import com.sza.fastmediasorter.domain.streams.marks.StreamMark
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordFile
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksState
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRecord
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRun
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksWriter
import com.sza.fastmediasorter.domain.usecase.streams.StreamMediaKindClassifier
import com.sza.fastmediasorter.testing.InMemoryRoomRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import timber.log.Timber
import java.io.File

/** STREAM-MARKS-SYNC rules 8, 18 and 20 on the phone's own tables. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamMarksLibraryRepositoryTest {

    @get:Rule
    val dbRule = InMemoryRoomRule { RuntimeEnvironment.getApplication() }

    @get:Rule
    val folder = TemporaryFolder()

    private val appScope = CoroutineScope(Dispatchers.Unconfined)
    private val dao get() = dbRule.db.streamSourceDao()
    private val sources by lazy {
        StreamSourceRepository(
            dbRule.db,
            dao,
            dbRule.db.streamQualityMemoryDao(),
            dbRule.db.streamUserStateDao(),
            appScope,
        )
    }
    private val library by lazy { StreamMarksLibraryRepository(dbRule.db, sources, StreamMediaKindClassifier()) }

    @After
    fun stopScope() = runBlocking { appScope.coroutineContext.job.cancelAndJoin() }

    @Test
    fun anUntouchedLibraryIsEmptyAndShowsNothing() = runTest {
        val marks = library.read()

        assertTrue(marks.isEmpty)
        assertTrue(marks.screen.pins.isEmpty())
    }

    @Test
    fun aRemovedPinAndADeletedChannelAreNoLongerHeld() = runTest {
        pinned("a")
        val deleted = pinned("b")
        sources.unpin("a")
        sources.remove(deleted)

        val marks = library.read()

        assertTrue(marks.screen.pins.isEmpty())
        assertFalse(marks.holds(StreamMark.PIN, url("a")))
        assertFalse(marks.holds(StreamMark.PIN, url("b")))
    }

    @Test
    fun aHiddenPinAndAPinGoneFromTheBankLeaveTheScreenAndStayHeld() = runTest {
        val hidden = pinned("hidden", origin = "CATALOG")
        pinned("gone", origin = "CATALOG")
        sources.hideByIdentity(requireNotNull(dao.identityOf(hidden.id)))
        dao.deleteCatalogByUrls(listOf(url("gone")))

        val marks = library.read()

        assertTrue(marks.screen.pins.isEmpty())
        assertTrue(marks.holds(StreamMark.PIN, url("hidden")))
        assertTrue(marks.holds(StreamMark.PIN, url("gone")))
        assertEquals(0, marks.staying)
    }

    @Test
    fun aSecretAndABroadcastStayHereAndAreCountedUnlessTheBankListsTheAddress() = runTest {
        pinned("own", address = "https://one.example/live?token=abc")
        pinned("broadcast", device = "device-1")
        pinned("bank", origin = "CATALOG", address = "https://two.example/live?token=abc")

        val marks = library.read()

        assertEquals(listOf("https://two.example/live?token=abc"), marks.screen.pins.map { it.url })
        assertEquals(2, marks.staying)
    }

    @Test
    fun aResultBringsChannelsAndStarsInAndASecondRunChangesNothing() = runTest {
        pinned("local")
        val state = stateOf(pins = listOf("new", "local"), stars = listOf("new"))

        val first = requireNotNull(library.apply(state, library.read()))
        val second = requireNotNull(library.apply(state, library.read()))

        assertEquals(listOf(url("new"), url("local")), first.shown.pins)
        assertEquals(listOf(url("new")), first.shown.favorites)
        assertEquals(listOf(1, 0, 1, 0, 1), first.counts())
        assertEquals("IMPORTED", dao.getByUrl(url("new"))?.sourceOrigin)
        assertEquals(listOf(0, 0, 0, 0, 0), second.counts())
        assertEquals(first.shown, second.shown)
    }

    @Test
    fun aMarkThatIsOffGoesAndItsChannelStays() = runTest {
        val source = pinned("a")
        dbRule.db.favoritesDao().insert(source.toStreamFavorite())
        val state = stateOf(pins = emptyList(), stars = emptyList(), off = listOf("a"))

        val applied = requireNotNull(library.apply(state, library.read()))

        assertEquals(listOf(0, 1, 0, 1, 0), applied.counts())
        assertNotNull(dao.getById("a"))
        assertFalse(library.read().holds(StreamMark.FAVORITE, url("a")))
    }

    @Test
    fun aPinThatStaysHereKeepsToThePinAboveIt() = runTest {
        pinned("c")
        pinned("private", address = "https://user:word@one.example/live")
        pinned("b")

        library.apply(stateOf(pins = listOf("c", "b"), stars = emptyList()), library.read())

        assertEquals(listOf("c", "b", "private"), sources.pinnedSnapshot().map { it.id })
    }

    @Test
    fun aTapDuringTheSyncIsNotOverwritten() = runTest {
        pinned("a")
        val seen = library.read()
        pinned("b")

        assertNull(library.apply(stateOf(pins = listOf("a"), stars = emptyList()), seen))
        assertEquals(listOf("b", "a"), sources.pinnedSnapshot().map { it.id })
    }

    @Test
    fun anEditedAddressTakesThePinWithIt() = runTest {
        pinned("a")

        sources.updateUserFields("a", url("moved"), "Moved", "AUDIO", category = null)

        val marks = library.read()
        assertEquals(listOf(url("moved")), marks.screen.pins.map { it.url })
        assertFalse(marks.holds(StreamMark.PIN, url("a")))
    }

    @Test
    fun aPrivateChannelIsInNoWrittenByteAndNoAddressIsLogged() = runTest {
        pinned("open")
        pinned("own", address = "https://one.example/live?token=abc")
        val lines = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                lines += message + t?.message.orEmpty()
            }
        }
        val account = EmptyAccount()
        val records = StreamMarksRecordFile({ File(folder.root, "marks.json") }, Dispatchers.Unconfined)

        Timber.plant(tree)
        try {
            StreamMarksSyncRun(records, library, "fms-android").sync(account)
        } finally {
            Timber.uproot(tree)
        }

        assertTrue("open.example" in account.written)
        assertFalse("one.example" in account.written)
        assertTrue(lines.none { "example" in it })
    }

    /** Holds nothing and keeps what is written to it. */
    private class EmptyAccount : StreamMarksCarrier, MarksInbox {
        var written = ""
        override val accountKey = "drive:1"
        override val states = emptyList<StreamMarksState>()
        override val hasNewer = false
        override val now = PINNED_AT
        override val awaitsOthers = false

        override suspend fun read(record: StreamMarksSyncRecord, isPublished: (String) -> Boolean): MarksInbox = this

        override suspend fun withdraw(record: StreamMarksSyncRecord) = Unit

        override suspend fun publish(state: StreamMarksState, writer: StreamMarksWriter): MarksPublication {
            written = writer.write(state).toString(Charsets.UTF_8)
            return MarksPublication(MarksAccountCursor())
        }
    }

    private fun MarksApplied.counts() =
        listOf(pinsAdded, pinsRemoved, favoritesAdded, favoritesRemoved, channelsAdded)

    private fun url(id: String) = "https://$id.example/stream"

    private suspend fun pinned(
        id: String,
        origin: String = "MANUAL",
        address: String = url(id),
        device: String? = null,
    ): StreamSourceEntity {
        val source = StreamSourceEntity(
            id = id,
            url = address,
            title = id,
            mediaKind = "AUDIO",
            sourceOrigin = origin,
            sortIndex = 0,
            addedAt = 1L,
            sourceDeviceId = device,
        )
        sources.add(source)
        sources.pinToTop(id)
        return requireNotNull(dao.getById(id))
    }

    /** The pins get falling stamps, so the state lists them in the given order. */
    private fun stateOf(pins: List<String>, stars: List<String>, off: List<String> = emptyList()): StreamMarksState {
        val channels = (pins + stars + off).distinct().associate { id ->
            val pin = register(id in pins, PINNED_AT - pins.indexOf(id)).takeIf { id in pins || id in off }
            val star = register(id in stars, PINNED_AT).takeIf { id in stars || id in off }
            StreamMarkAddress.identityOf(url(id)) to MarkedChannel(ChannelDetails(url(id), id, "audio"), pin, star)
        }
        return StreamMarksState(channels, order = null)
    }

    private fun register(on: Boolean, at: Long) = MarkRegister(on, at, by = "00000000-0000-4000-8000-000000000001")

    private companion object {
        const val PINNED_AT = 1_000L
    }
}
