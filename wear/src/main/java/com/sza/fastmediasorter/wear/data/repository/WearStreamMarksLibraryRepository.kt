package com.sza.fastmediasorter.wear.data.repository

import com.sza.fastmediasorter.domain.streams.marks.ChannelDetails
import com.sza.fastmediasorter.domain.streams.marks.DeviceMarks
import com.sza.fastmediasorter.domain.streams.marks.MarksApplied
import com.sza.fastmediasorter.domain.streams.marks.ShownMarks
import com.sza.fastmediasorter.domain.streams.marks.StreamMark
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksLibrary
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksLists
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksScreen
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksState
import com.sza.fastmediasorter.wear.di.IoDispatcher
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.wear.domain.model.WearFavoriteRecord
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.model.foldWearStreamIdentity
import com.sza.fastmediasorter.wear.domain.model.toFavoriteRecord
import com.sza.fastmediasorter.wear.domain.repository.WearFavoritesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import com.sza.fastmediasorter.wear.domain.usecase.ClassifyWearStreamMediaKindUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The watch's library as STREAM-MARKS-SYNC sees it: a pin is the phone's cached pin or the watch's own one, a star is
 * a stream favourite. Channels are found by [foldWearStreamIdentity], the key both stores compare by; the identities
 * of the contract stay on the other side of [StreamMarksLibrary].
 *
 * Nothing written here is queued for the phone: the marks came from an account, not from a tap on the watch.
 */
@Singleton
class WearStreamMarksLibraryRepository @Inject constructor(
    private val channelRepository: WearStreamChannelRepository,
    private val watchPins: WearStreamPinsRepository,
    private val phonePins: WearPhonePinsRepository,
    private val favorites: WearFavoritesRepository,
    private val classifier: ClassifyWearStreamMediaKindUseCase,
    @IoDispatcher private val io: CoroutineDispatcher,
) : StreamMarksLibrary {

    private val turn = Mutex()

    /** Everything one step needs to know, read once. */
    private class Rows(
        val channels: List<WearStreamChannel>,
        /** The pins as the list ranks them: the phone's in its order, then the watch's own. */
        val pinKeys: List<String>,
        val stars: List<WearFavoriteRecord>,
        val published: Set<String>,
    ) {
        // Rule 21: a channel of the published bank stands for its twins, and its title stays the bank's.
        val byKey: Map<String, WearStreamChannel> = channels.groupBy { foldWearStreamIdentity(it.url) }
            .mapValues { (_, twins) -> twins.firstOrNull { it.origin == null } ?: twins.first() }
        val starKeys: Set<String> = stars.mapTo(HashSet()) { foldWearStreamIdentity(it.filePath) }

        fun channelOf(star: WearFavoriteRecord): WearStreamChannel? = byKey[foldWearStreamIdentity(star.filePath)]
    }

    override suspend fun read(): DeviceMarks = withContext(io) { marksOf(rows()) }

    override suspend fun apply(state: StreamMarksState, seen: DeviceMarks): MarksApplied? = turn.withLock {
        withContext(io) {
            val rows = rows()
            if (marksOf(rows).screen == seen.screen) write(state, rows) else null
        }
    }

    private suspend fun rows(): Rows {
        val channels = channelRepository.getAllChannels()
        return Rows(
            channels = channels,
            pinKeys = (phonePins.observeOrder().value + watchPins.getWatchPins()).distinct(),
            stars = favorites.getFavorites().filter { it.sourceId == SOURCE_ID_STREAM },
            published = channels.asSequence()
                .filter { it.origin == null && mayBePrivate(it.url) }
                .filter { StreamMarkAddress.verdictOf(it.url) == StreamMarkAddress.Verdict.PRIVATE }
                .mapTo(HashSet()) { StreamMarkAddress.identityOf(it.url) },
        )
    }

    // The bank runs to thousands of rows, and only an address with one of these can be private at all.
    private fun mayBePrivate(url: String): Boolean = PRIVATE_HINTS.any { url.contains(it) }

    private fun marksOf(rows: Rows): DeviceMarks {
        val travels = { address: String, channel: WearStreamChannel? ->
            channel?.hasBroadcast != true &&
                StreamMarkAddress.verdictOf(address, rows.published::contains) == StreamMarkAddress.Verdict.OK
        }
        val (pins, stayingPins) = rows.pinKeys.mapNotNull(rows.byKey::get).partition { travels(it.url, it) }
        val (stars, stayingStars) = rows.stars.partition { travels(it.filePath, rows.channelOf(it)) }
        val staying = stayingPins.map { it.url } + stayingStars.map { it.filePath }
        return DeviceMarks(
            screen = StreamMarksScreen(
                pins = pins.distinctBy { StreamMarkAddress.identityOf(it.url) }.map(::detailsOf),
                favorites = stars.distinctBy { StreamMarkAddress.identityOf(it.filePath) }
                    .map { star -> rows.channelOf(star)?.let(::detailsOf) ?: starDetails(star) },
            ),
            // A channel the catalogue lost still has its mark here, so it was not taken off (rule 18).
            holds = { mark, address ->
                val key = foldWearStreamIdentity(address)
                if (mark == StreamMark.PIN) key in rows.pinKeys else key in rows.starKeys
            },
            isPublished = rows.published::contains,
            staying = staying.distinctBy { StreamMarkAddress.identityOf(it) }.size,
            isEmpty = rows.channels.isEmpty() && rows.pinKeys.isEmpty(),
        )
    }

    private suspend fun write(state: StreamMarksState, rows: Rows): MarksApplied {
        val pins = StreamMarksLists.pins(state).map { state.channels.getValue(it).details }
        // A star that is here already needs no channel: the catalogue may have lost it and the star stayed.
        val newStars = StreamMarksLists.favorites(state).map { state.channels.getValue(it).details }
            .filter { foldWearStreamIdentity(it.url) !in rows.starKeys }
        val channels = channelsFor(pins + newStars, rows)

        val pinKeys = pins.map { foldWearStreamIdentity(it.url) }.distinct()
        val unpinned = keysOff(state, StreamMark.PIN).filterTo(HashSet()) { it in rows.pinKeys }
        writePins(pinKeys, unpinned)

        val starred = newStars.mapNotNull { channels[foldWearStreamIdentity(it.url)] }
            .distinctBy { foldWearStreamIdentity(it.url) }
        val unstarred = keysOff(state, StreamMark.FAVORITE).filterTo(HashSet()) { it in rows.starKeys }
        favorites.applySyncedStreamStars(starred.map { it.toFavoriteRecord() }, unstarred)

        val pinned = pinKeys - rows.pinKeys.toSet()
        val screen = marksOf(rows()).screen
        return MarksApplied(
            shown = ShownMarks(screen.pins.map { it.url }, screen.favorites.map { it.url }),
            pinsAdded = pinned.size,
            pinsRemoved = unpinned.size,
            favoritesAdded = starred.size,
            favoritesRemoved = unstarred.size,
            channelsAdded = (pinned + starred.map { foldWearStreamIdentity(it.url) }).distinct().size,
        )
    }

    // The synced order lives in the watch's own pins: a pin left in the phone's cache would rank by the phone's order.
    private suspend fun writePins(synced: List<String>, unpinned: Set<String>) {
        val cached = phonePins.observeOrder().value
        val kept = cached.filterNot { it in unpinned || it in synced }
        if (kept.size != cached.size) phonePins.replaceAll(kept)
        watchPins.applySyncedPins(synced, unpinned)
    }

    /** The channels whose [mark] is off, unless another address of the same channel has it on. */
    private fun keysOff(state: StreamMarksState, mark: StreamMark): Set<String> {
        val touched = state.channels.values.filter { it.register(mark) != null }
        val (on, off) = touched.partition { it.isOn(mark) }
        return off.mapTo(LinkedHashSet()) { foldWearStreamIdentity(it.details.url) } -
            on.mapTo(HashSet()) { foldWearStreamIdentity(it.details.url) }
    }

    /** The channels of the [marked] addresses by their key; what the watch does not have comes in as its own. */
    private suspend fun channelsFor(marked: List<ChannelDetails>, rows: Rows): Map<String, WearStreamChannel> {
        val missing = marked.associateBy { foldWearStreamIdentity(it.url) }
            .filterKeys { it !in rows.byKey }
            .mapValues { (_, details) -> ownChannel(details) }
        if (missing.isNotEmpty()) channelRepository.saveChannels(rows.channels + missing.values)
        return rows.byKey + missing
    }

    private fun detailsOf(channel: WearStreamChannel) =
        ChannelDetails(channel.url, channel.name, channel.mediaKind.lowercase(Locale.ROOT))

    private fun starDetails(star: WearFavoriteRecord) = ChannelDetails(
        star.filePath,
        star.displayName,
        if (star.mimeType?.startsWith("video") == true) "video" else "audio",
    )

    // The origin of a channel sent by the phone is the one a catalogue refresh keeps.
    private fun ownChannel(details: ChannelDetails) = WearStreamChannel(
        id = UUID.randomUUID().toString(),
        name = details.title.ifBlank { details.url },
        url = details.url,
        mediaKind = classifier.resolve(details.mediaKind?.uppercase(Locale.ROOT).orEmpty(), details.url),
        origin = WearStreamChannel.ORIGIN_PHONE,
    )

    private companion object {
        val PRIVATE_HINTS = listOf("?", "@", "/live/", "/movie/", "/series/", "/v2/b/")
    }
}
