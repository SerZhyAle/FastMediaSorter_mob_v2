package com.sza.fastmediasorter.wear.data.repository

import android.content.Context
import com.google.gson.Gson
import com.sza.fastmediasorter.domain.streams.marks.ChannelDetails
import com.sza.fastmediasorter.domain.streams.marks.MarkRegister
import com.sza.fastmediasorter.domain.streams.marks.MarkedChannel
import com.sza.fastmediasorter.domain.streams.marks.ShownMarks
import com.sza.fastmediasorter.domain.streams.marks.StreamMark
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksState
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import com.sza.fastmediasorter.wear.domain.usecase.ClassifyWearStreamMediaKindUseCase
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** STREAM-MARKS-SYNC rules 18 and 20 on the watch's own stores. */
class WearStreamMarksLibraryRepositoryTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val channels = InMemoryChannels()
    private val context by lazy { mockk<Context> { every { filesDir } returns folder.root } }
    private val phonePins by lazy { WearPhonePinsRepository(context, Gson()) }
    private val watchPins by lazy { WearStreamPinsRepository(context, Gson(), phonePins) }
    private val favorites by lazy {
        val preferences = InMemorySharedPreferences()
        WearFavoritesRepositoryImpl({ preferences }, Gson(), mockk(relaxed = true))
    }
    private val library by lazy {
        WearStreamMarksLibraryRepository(
            channels,
            watchPins,
            phonePins,
            favorites,
            ClassifyWearStreamMediaKindUseCase(),
            Dispatchers.Unconfined,
        )
    }

    @Test
    fun `a channel the watch does not list comes in and its mark is read back`() = runTest {
        val applied = library.apply(stateOf(on = true), library.read())

        val marks = library.read()
        assertEquals(1, applied?.channelsAdded)
        assertEquals(listOf(URL), marks.screen.pins.map { it.url })
        assertEquals(listOf(URL), marks.screen.favorites.map { it.url })
        assertEquals(WearStreamChannel.ORIGIN_PHONE, channels.stored.single().origin)
        assertTrue(watchPins.getPendingDelta().isEmpty())
        assertTrue(favorites.getPendingDelta().isEmpty())
    }

    @Test
    fun `a mark taken off elsewhere leaves both pin sets and the stars`() = runTest {
        library.apply(stateOf(on = true), library.read())
        phonePins.replaceAll(watchPins.getWatchPins().toList())

        library.apply(stateOf(on = false), library.read())

        val marks = library.read()
        assertTrue(marks.screen.pins.isEmpty())
        assertTrue(marks.screen.favorites.isEmpty())
        assertTrue(watchPins.getPendingDelta().isEmpty())
        assertTrue(favorites.getPendingDelta().isEmpty())
    }

    @Test
    fun `a cleared list reports no removal`() = runTest {
        library.apply(stateOf(on = true), library.read())
        channels.clear()

        val marks = library.read()

        assertTrue(marks.screen.pins.isEmpty())
        assertTrue(marks.holds(StreamMark.PIN, URL))
        assertEquals(
            setOf(StreamMarkAddress.identityOf(URL)),
            marks.heldOf(ShownMarks(listOf(URL), emptyList())),
        )
    }

    @Test
    fun `nothing is written when the person tapped meanwhile`() = runTest {
        val seen = library.read()
        channels.saveChannels(listOf(WearStreamChannel("1", "One", URL, "AUDIO")))
        watchPins.setPin(URL, true)

        assertNull(library.apply(stateOf(on = false), seen))
        assertTrue(watchPins.isPinned(URL))
    }

    private fun stateOf(on: Boolean): StreamMarksState {
        val register = MarkRegister(on, if (on) 1L else 2L, "other")
        val channel = MarkedChannel(ChannelDetails(URL, "Radio", "audio"), pin = register, favorite = register)
        return StreamMarksState(mapOf(StreamMarkAddress.identityOf(URL) to channel), order = null)
    }

    private class InMemoryChannels : WearStreamChannelRepository {
        var stored: List<WearStreamChannel> = emptyList()

        override suspend fun getAllChannels() = stored

        override fun observeChannels(): Flow<List<WearStreamChannel>> = flowOf(stored)

        override suspend fun saveChannels(channels: List<WearStreamChannel>) {
            stored = channels
        }

        override suspend fun clear() {
            stored = emptyList()
        }

        override suspend fun upsertChannel(channel: WearStreamChannel): Boolean {
            stored = stored + channel
            return true
        }
    }

    private companion object {
        const val URL = "https://radio.example/live"
    }
}
