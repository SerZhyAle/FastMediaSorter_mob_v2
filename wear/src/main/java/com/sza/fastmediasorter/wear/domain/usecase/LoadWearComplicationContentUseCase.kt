package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.model.LastUsedKind
import com.sza.fastmediasorter.wear.domain.model.LastUsedResource
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_LOCAL
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.wear.domain.model.WearComplicationContent
import com.sza.fastmediasorter.wear.domain.model.WearComplicationKind
import com.sza.fastmediasorter.wear.domain.model.WearDestinationId
import com.sza.fastmediasorter.wear.domain.model.WearLaunchTarget
import com.sza.fastmediasorter.wear.domain.model.WearNowPlaying
import com.sza.fastmediasorter.wear.domain.model.WearTileTargetRef
import com.sza.fastmediasorter.wear.domain.model.normalizeWearStreamUrl
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.WearFavoritesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearNowPlayingRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import dagger.Lazy
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * S2047: loads complication content for Wear OS complication data sources from local repositories only.
 *
 * ADR-2: no network call, no Data Layer call to phone, no Wearable clients.
 */
class LoadWearComplicationContentUseCase @Inject constructor(
    private val resolveLastUsedResourceUseCase: ResolveLastUsedResourceUseCase,
    // S3368: Lazy - a complication service start must not construct the network-source repository's
    // protocol stacks; only a RESOURCE-kind last-used entry reads the sources, and only when that
    // complication is actually rendered.
    private val networkSourceRepository: Lazy<NetworkSourceRepository>,
    private val wearFavoritesRepository: WearFavoritesRepository,
    private val wearNowPlayingRepository: WearNowPlayingRepository,
    // Lazy so the catalog JSON is read only when a legacy/missing streamUrl record needs title recovery.
    private val streamChannelRepository: Lazy<WearStreamChannelRepository>
) {
    suspend operator fun invoke(kind: WearComplicationKind): WearComplicationContent = when (kind) {
        WearComplicationKind.LAST_RESOURCE -> loadLastResourceContent()
        WearComplicationKind.FAVOURITES_COUNT -> loadFavouritesCountContent()
        WearComplicationKind.NOW_PLAYING -> loadNowPlayingContent()
    }

    /**
     * S2499: the newest entry is not necessarily a network source any more.
     *
     * Before that ticket the whole method assumed it was, so a user whose newest item became a channel
     * lost the complication entirely - it answered [WearComplicationContent.Empty], which reads as
     * "nothing has been opened". A channel needs no second lookup: the resolver has already dropped it
     * if the catalog no longer lists it, and it carried the live channel's name across.
     */
    private suspend fun loadLastResourceContent(): WearComplicationContent {
        val newest = resolveLastUsedResourceUseCase().first().firstOrNull()
        val target = newest?.let { lastResourceTarget(it) }
        return if (target == null) {
            WearComplicationContent.Empty
        } else {
            WearComplicationContent.LastResource(
                caption = target.caption,
                launchTarget = WearLaunchTarget.Open(target.ref)
            )
        }
    }

    /** Null means the newest entry no longer addresses anything this watch can open. */
    private suspend fun lastResourceTarget(newest: LastUsedResource): LastResourceTarget? =
        when (newest.kind) {
            // The channel's caption comes from the entry, which the resolver already refreshed from
            // the live catalog row - a second lookup here would answer the same thing.
            LastUsedKind.STREAM -> LastResourceTarget(newest.name, WearTileTargetRef.Stream(newest.id))

            // A source's caption is read from the store rather than from the entry, which is what
            // keeps a renamed source current on the complication.
            LastUsedKind.RESOURCE -> networkSourceRepository.get().getAllSources()
                .find { it.id == newest.id }
                ?.let { source ->
                    LastResourceTarget(
                        caption = source.name,
                        ref = WearTileTargetRef.Resource(
                            id = source.id,
                            type = source.type,
                            server = source.server,
                            port = source.port,
                            shareName = source.shareName,
                            basePath = source.basePath
                        )
                    )
                }
        }

    private data class LastResourceTarget(val caption: String, val ref: WearTileTargetRef)

    private suspend fun loadFavouritesCountContent(): WearComplicationContent {
        val favorites = wearFavoritesRepository.getFavorites()
        if (favorites.isEmpty()) return WearComplicationContent.Empty

        return WearComplicationContent.FavoritesCount(
            count = favorites.size,
            launchTarget = WearLaunchTarget.Open(WearTileTargetRef.Favourites)
        )
    }

    private suspend fun loadNowPlayingContent(): WearComplicationContent {
        val nowPlaying = wearNowPlayingRepository.nowPlaying.first()
        if (!nowPlaying.hasContent) return WearComplicationContent.Empty

        return WearComplicationContent.NowPlaying(
            title = nowPlaying.title,
            subtitle = nowPlaying.subtitle,
            isPlaying = nowPlaying.isPlaying,
            launchTarget = nowPlayingLaunchTarget(nowPlaying)
        )
    }

    private suspend fun nowPlayingLaunchTarget(nowPlaying: WearNowPlaying): WearLaunchTarget {
        val streamUrl = nowPlaying.streamUrl?.takeIf { it.isNotBlank() }
        val file = nowPlaying.fileTarget?.takeIf {
            it.uri.isNotBlank() && it.name.isNotBlank() && it.mimeType.isNotBlank()
        }
        return when {
            streamUrl != null -> WearLaunchTarget.Open(WearTileTargetRef.Stream(normalizeWearStreamUrl(streamUrl)))
            file == null -> resolveFallbackStreamUrl(nowPlaying)
                ?.let { WearLaunchTarget.Open(WearTileTargetRef.Stream(it)) }
                ?: WearLaunchTarget.Destination(WearDestinationId.HOME)
            else -> {
                val sourceId = file.sourceId?.takeIf {
                    it.isNotBlank() && it != SOURCE_ID_LOCAL && it != SOURCE_ID_STREAM
                }
                if (sourceId != null) {
                    WearLaunchTarget.NetworkFile(sourceId, file.uri, file.name, file.mimeType)
                } else {
                    WearLaunchTarget.LocalFile(file.uri, file.name, file.mimeType)
                }
            }
        }
    }

    /**
     * FMSAND-5781: recovers a stream URL for legacy/missing streamUrl now-playing records by matching
     * the recorded title or subtitle against recent stream entries and then the live channel catalog.
     */
    private suspend fun resolveFallbackStreamUrl(nowPlaying: WearNowPlaying): String? {
        val candidates = listOfNotNull(
            nowPlaying.title.trim().takeIf { it.isNotBlank() },
            nowPlaying.subtitle?.trim()?.takeIf { it.isNotBlank() }
        )
        if (candidates.isEmpty()) return null
        val recentMatch = resolveLastUsedResourceUseCase().first()
            .firstOrNull { entry ->
                entry.kind == LastUsedKind.STREAM &&
                    candidates.any { candidate -> entry.name.trim().equals(candidate, ignoreCase = true) }
            }
        val matchedUrl = recentMatch?.id ?: streamChannelRepository.get().getAllChannels()
            .firstOrNull { channel ->
                candidates.any { candidate -> channel.name.trim().equals(candidate, ignoreCase = true) }
            }?.url
        return matchedUrl?.let(::normalizeWearStreamUrl)
    }
}
