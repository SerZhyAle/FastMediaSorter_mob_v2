package com.sza.fastmediasorter.data.repository

import androidx.room.withTransaction
import com.sza.fastmediasorter.data.local.db.AppDatabase
import com.sza.fastmediasorter.data.local.db.FavoritesDao
import com.sza.fastmediasorter.data.local.db.FavoritesEntity
import com.sza.fastmediasorter.data.local.db.StreamMarksDao
import com.sza.fastmediasorter.data.local.db.StreamSourceDao
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.local.db.StreamUserStateDao
import com.sza.fastmediasorter.data.local.db.toStreamFavorite
import com.sza.fastmediasorter.data.util.StreamChannelIdentity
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
import com.sza.fastmediasorter.domain.usecase.streams.StreamMediaKindClassifier
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The phone's library as STREAM-MARKS-SYNC sees it: pins live in `stream_user_state` with a projection on the catalog
 * rows, stars live in `favorites`. Channels are found by [StreamChannelIdentity], the key both tables are filed under;
 * the identities of the contract stay on the other side of [StreamMarksLibrary].
 */
@Singleton
class StreamMarksLibraryRepository @Inject constructor(
    private val db: AppDatabase,
    private val sources: StreamSourceRepository,
    private val classifier: StreamMediaKindClassifier,
) : StreamMarksLibrary {

    private val sourceDao: StreamSourceDao get() = db.streamSourceDao()
    private val marksDao: StreamMarksDao get() = db.streamMarksDao()
    private val stateDao: StreamUserStateDao get() = db.streamUserStateDao()
    private val favoritesDao: FavoritesDao get() = db.favoritesDao()

    /** Everything one transaction needs to know, read once. */
    private class Rows(
        val pinned: List<StreamSourceEntity>,
        /** The pins as they stand, a pin without a catalog row after the others. */
        val pinnedKeys: List<String>,
        val stars: List<FavoritesEntity>,
        val starSources: Map<String, StreamSourceEntity>,
        val hidden: Set<String>,
        val published: Set<String>,
        val isEmpty: Boolean,
    ) {
        val starKeys: Set<String> = stars.mapTo(HashSet()) { StreamChannelIdentity.of(it.uri) }
    }

    override suspend fun read(): DeviceMarks = db.withTransaction { marksOf(rows()) }

    override suspend fun apply(state: StreamMarksState, seen: DeviceMarks): MarksApplied? = db.withTransaction {
        val rows = rows()
        if (marksOf(rows).screen == seen.screen) write(state, rows) else null
    }

    private suspend fun rows(): Rows {
        val pinned = sourceDao.pinnedSnapshot()
        val stars = favoritesDao.getAllFavoritesSync().filter { it.kind == FavoritesEntity.KIND_STREAM }
        val pinnedKeys = pinned.map { it.identityKey } + stateDao.pinnedSnapshot().map { it.identityKey }
        return Rows(
            pinned = pinned,
            pinnedKeys = pinnedKeys.distinct(),
            stars = stars,
            starSources = sourcesByKey(stars.map { StreamChannelIdentity.of(it.uri) }),
            hidden = marksDao.hiddenIdentities().toSet(),
            published = marksDao.catalogUrlsWithPossibleSecrets()
                .filter { StreamMarkAddress.verdictOf(it) == StreamMarkAddress.Verdict.PRIVATE }
                .mapTo(HashSet()) { StreamMarkAddress.identityOf(it) },
            isEmpty = pinnedKeys.isEmpty() && marksDao.hasNoSource(),
        )
    }

    private fun marksOf(rows: Rows): DeviceMarks {
        val travels = { address: String, source: StreamSourceEntity? ->
            source?.isBroadcast() != true &&
                StreamMarkAddress.verdictOf(address, rows.published::contains) == StreamMarkAddress.Verdict.OK
        }
        val (pins, stayingPins) = rows.pinned.partition { travels(it.url, it) }
        val (stars, stayingStars) = rows.stars.partition { travels(it.uri, rows.sourceOf(it)) }
        val staying = stayingPins.map { it.url } + stayingStars.map { it.uri }
        return DeviceMarks(
            screen = StreamMarksScreen(
                pins = pins.filter { it.identityKey !in rows.hidden }
                    .groupBy { StreamMarkAddress.identityOf(it.url) }.values
                    .map { twins -> detailsOf(preferred(twins)) },
                favorites = stars.distinctBy { StreamMarkAddress.identityOf(it.uri) }
                    .map { star -> rows.sourceOf(star)?.let { detailsOf(it) } ?: starDetails(star) },
            ),
            holds = { mark, address ->
                val key = StreamChannelIdentity.of(address)
                if (mark == StreamMark.PIN) key in rows.pinnedKeys else key in rows.starKeys
            },
            isPublished = rows.published::contains,
            staying = staying.distinctBy { StreamMarkAddress.identityOf(it) }.size,
            isEmpty = rows.isEmpty,
        )
    }

    private suspend fun write(state: StreamMarksState, rows: Rows): MarksApplied {
        val pins = StreamMarksLists.pins(state).map { state.channels.getValue(it).details }
        // A star that is here already needs no channel: the person may have deleted it and kept the star.
        val newStars = StreamMarksLists.favorites(state).map { state.channels.getValue(it).details }
            .filter { StreamChannelIdentity.of(it.url) !in rows.starKeys }
        val channels = sourcesFor(pins + newStars)

        val pinKeys = pins.mapNotNull { channels[StreamChannelIdentity.of(it.url)]?.identityKey }.distinct()
        val unpinned = keysOff(state, StreamMark.PIN).filter { it in rows.pinnedKeys }
        writePins(rows, pinKeys, unpinned)

        val starred = newStars.mapNotNull { channels[StreamChannelIdentity.of(it.url)] }.distinctBy { it.identityKey }
        val unstarredKeys = keysOff(state, StreamMark.FAVORITE)
        val unstarred = rows.stars.filter { StreamChannelIdentity.of(it.uri) in unstarredKeys }
        starred.forEach { favoritesDao.insert(it.toStreamFavorite()) }
        unstarred.forEach { favoritesDao.deleteByUri(it.uri) }

        val pinned = pinKeys - rows.pinnedKeys.toSet()
        val screen = marksOf(rows()).screen
        return MarksApplied(
            shown = ShownMarks(screen.pins.map { it.url }, screen.favorites.map { it.url }),
            pinsAdded = pinned.size,
            pinsRemoved = unpinned.size,
            favoritesAdded = starred.size,
            favoritesRemoved = unstarred.size,
            channelsAdded = (pinned + starred.map { it.identityKey }).distinct().size,
        )
    }

    private suspend fun writePins(rows: Rows, synced: List<String>, unpinned: List<String>) {
        unpinned.forEach { sources.unpinByIdentity(it) }
        val kept = rows.pinnedKeys - unpinned.toSet()
        val arranged = arrange(kept, synced)
        // A pin whose channel just came back to the library stands in its place already, but not on the new row.
        val isProjected = rows.pinned.map { it.identityKey }.containsAll(synced)
        if (arranged != kept || !isProjected) {
            val now = System.currentTimeMillis()
            arranged.forEachIndexed { index, key ->
                stateDao.setPin(key, pinned = true, sortIndex = index, atMillis = now)
                sourceDao.pinByIdentity(key, index)
            }
        }
    }

    // The synced pins stand in the order of the state; a pin that never leaves this device keeps to the pin above it.
    private fun arrange(standing: List<String>, synced: List<String>): List<String> {
        val placed = synced.toSet()
        val followers = mutableMapOf<String?, MutableList<String>>()
        var above: String? = null
        for (key in standing) {
            if (key in placed) above = key else followers.getOrPut(above) { mutableListOf() }.add(key)
        }
        return followers[null].orEmpty() + synced.flatMap { listOf(it) + followers[it].orEmpty() }
    }

    /** The channels whose [mark] is off, unless another address of the same channel has it on. */
    private fun keysOff(state: StreamMarksState, mark: StreamMark): Set<String> {
        val touched = state.channels.values.filter { it.register(mark) != null }
        val (on, off) = touched.partition { it.isOn(mark) }
        return off.mapTo(LinkedHashSet()) { StreamChannelIdentity.of(it.details.url) } -
            on.mapTo(HashSet()) { StreamChannelIdentity.of(it.details.url) }
    }

    /** The rows of the [marked] channels by their key; what the library does not have comes in as imported. */
    private suspend fun sourcesFor(marked: List<ChannelDetails>): Map<String, StreamSourceEntity> {
        val wanted = marked.associateBy { StreamChannelIdentity.of(it.url) }
        val known = sourcesByKey(wanted.keys)
        val missing = wanted.filterKeys { it !in known }.values.map(::importedSource)
        if (missing.isNotEmpty()) sources.addAllIgnoringDuplicates(missing)
        return if (missing.isEmpty()) known else sourcesByKey(wanted.keys)
    }

    private suspend fun sourcesByKey(keys: Collection<String>): Map<String, StreamSourceEntity> =
        keys.distinct().chunked(SQLITE_IN_CLAUSE_LIMIT)
            .flatMap { marksDao.sourcesByIdentities(it) }
            .groupBy { it.identityKey }
            .mapValues { (_, twins) -> preferred(twins) }

    // Rule 21: a channel of the published bank stands for its twins, and its title stays the bank's.
    private fun preferred(twins: List<StreamSourceEntity>): StreamSourceEntity =
        twins.firstOrNull { it.sourceOrigin == ORIGIN_CATALOG } ?: twins.first()

    private fun Rows.sourceOf(star: FavoritesEntity): StreamSourceEntity? =
        starSources[StreamChannelIdentity.of(star.uri)]

    private fun detailsOf(source: StreamSourceEntity) =
        ChannelDetails(source.url, source.title, source.mediaKind.lowercase(Locale.ROOT))

    private fun starDetails(star: FavoritesEntity) =
        ChannelDetails(star.uri, star.displayName, star.streamMediaKind?.lowercase(Locale.ROOT))

    private fun importedSource(channel: ChannelDetails) = StreamSourceEntity(
        id = UUID.randomUUID().toString(),
        url = channel.url,
        title = channel.title,
        mediaKind = channel.mediaKind?.uppercase(Locale.ROOT) ?: classifier.classify(channel.url),
        sourceOrigin = ORIGIN_IMPORTED,
        sortIndex = 0,
        addedAt = System.currentTimeMillis(),
    )

    // An address of a live broadcast belongs to one session (rule 8).
    private fun StreamSourceEntity.isBroadcast(): Boolean =
        listOfNotNull(sourceDeviceId, broadcastEndpoints, exchangeEntryId, exchangeBroadcastId).isNotEmpty()

    private companion object {
        const val ORIGIN_CATALOG = "CATALOG"
        const val ORIGIN_IMPORTED = "IMPORTED"

        // SQLite caps the host parameters of one statement at 999 on the API levels the app still ships to.
        const val SQLITE_IN_CLAUSE_LIMIT = 900
    }
}
