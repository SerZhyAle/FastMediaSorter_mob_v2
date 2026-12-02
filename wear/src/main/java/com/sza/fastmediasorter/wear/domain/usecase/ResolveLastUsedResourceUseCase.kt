package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.model.LastUsedKind
import com.sza.fastmediasorter.wear.domain.model.LastUsedResource
import com.sza.fastmediasorter.wear.domain.model.NetworkSource
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.model.normalizeWearStreamUrl
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import javax.inject.Inject

/**
 * S1836: a home shortcut may only point at a source that is still there.
 *
 * A remembered source can be deleted on the watch or stop arriving from the phone, and an entry written
 * by a build that stored only the name carries no identifier at all. Both are dropped here, so the home
 * screen has one list to render instead of a second rule to keep in step with the first.
 *
 * S1974: a list rather than a single value, and the stored order - newest first - is preserved, because
 * the screen fills its first row left to right with as many of these as it has columns.
 *
 * S2499: an entry can also name a channel, and the store that proves it still exists is chosen by the
 * entry's kind. The drop rule stays one rule for both: a target the store no longer lists leaves the
 * row rather than becoming a cell that addresses nothing.
 */
class ResolveLastUsedResourceUseCase @Inject constructor(
    private val preferencesRepository: WearPreferencesRepository,
    private val networkSourceRepository: NetworkSourceRepository,
    private val streamChannelRepository: WearStreamChannelRepository
) {

    /** The first value already carries every channel entry, so it waits for the catalog to be read. */
    operator fun invoke(): Flow<List<LastUsedResource>> = resolve(streamChannelRepository.observeChannels())

    /**
     * S4942: the screen's form - the sources resolve at once and the channel entries join when the catalog
     * has been read. The catalog runs to megabytes on a watch, and a screen that waited for its first
     * value showed nothing at all for as long as that read took.
     */
    fun observeProgressively(): Flow<List<LastUsedResource>> =
        resolve(streamChannelRepository.observeChannels().onStart<List<WearStreamChannel>?> { emit(null) })

    // A null catalog means "not read yet": channel entries are left out rather than shown unproven, since
    // a shortcut is only offered for a target the store lists.
    private fun resolve(catalog: Flow<List<WearStreamChannel>?>): Flow<List<LastUsedResource>> = combine(
        preferencesRepository.lastUsedResources,
        networkSourceRepository.observeSources(),
        catalog
    ) { remembered, sources, channels ->
        val wanted = remembered.filter { it.kind == LastUsedKind.STREAM }.mapTo(HashSet()) { it.id }
        val streams = channels?.let { findByAddress(it, wanted) }.orEmpty()
        remembered.mapNotNull { target ->
            when (target.kind) {
                LastUsedKind.RESOURCE -> target.resolveAgainstSources(sources)
                LastUsedKind.STREAM -> streams[target.id]?.let { target.resolveAgainstChannel(it) }
            }
        }
    }.flowOn(Dispatchers.Default)

    /**
     * S2129: the same lookup that proves the source still exists also carries its icon across.
     * Enriching here rather than in the stored history keeps the icon current when the owner
     * repoints it on the phone, and leaves the stored record's fields untouched.
     */
    private fun LastUsedResource.resolveAgainstSources(sources: List<NetworkSource>): LastUsedResource? =
        sources.firstOrNull { it.id == id }?.let { copy(iconId = it.iconId) }

    /**
     * S4942: one pass over the catalog for all the remembered addresses, stopping once each is found.
     * The catalog holds thousands of rows and every row's address has to be parsed to be compared, so
     * a pass per remembered stream froze the home screen. The first matching row wins.
     */
    private fun findByAddress(
        channels: List<WearStreamChannel>,
        wanted: Set<String>
    ): Map<String, WearStreamChannel> {
        val found = HashMap<String, WearStreamChannel>()
        val rows = channels.iterator()
        while (found.size < wanted.size && rows.hasNext()) {
            val channel = rows.next()
            val address = normalizeWearStreamUrl(channel.url)
            if (address in wanted && address !in found) found[address] = channel
        }
        return found
    }

    /**
     * S2499: the caption and favicon index are taken from the live catalog row, which keeps a renamed
     * or re-indexed channel current on the home screen.
     */
    private fun LastUsedResource.resolveAgainstChannel(channel: WearStreamChannel): LastUsedResource =
        copy(name = channel.name, faviconIndex = channel.faviconIndex)
}
