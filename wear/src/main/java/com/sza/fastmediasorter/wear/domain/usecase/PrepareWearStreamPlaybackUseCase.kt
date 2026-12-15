package com.sza.fastmediasorter.wear.domain.usecase

import android.net.Uri
import com.google.gson.JsonElement
import com.sza.fastmediasorter.wear.data.exchange.WearBroadcastCredentials
import com.sza.fastmediasorter.wear.data.exchange.WearBroadcastEndpoints
import com.sza.fastmediasorter.wear.data.exchange.WearBroadcastPassStore
import com.sza.fastmediasorter.wear.data.exchange.WearBroadcastPlaybackResolver
import com.sza.fastmediasorter.wear.data.exchange.WearDirectoryBroadcast
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.wear.domain.model.WearBroadcastPlayback
import com.sza.fastmediasorter.wear.domain.model.WearBroadcastRoute
import com.sza.fastmediasorter.wear.domain.model.WearBroadcastStartState
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.model.WearStreamPlaybackTarget
import com.sza.fastmediasorter.wear.domain.model.foldWearStreamIdentity
import com.sza.fastmediasorter.wear.domain.model.normalizeWearStreamUrl
import com.sza.fastmediasorter.wear.domain.repository.PlaybackSetManager
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import com.sza.fastmediasorter.wear.domain.repository.SelectedMediaManager
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamUsageRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * S1944: turns a channel into "what the player needs to start", so that both ways of reaching a
 * player agree by construction.
 *
 * Extracted from the streams list's ViewModel (S1708/S1871) because it stopped being the only
 * entrance: the phone can now ask the watch to open a channel, and that request arrives at the Data
 * Layer listener, nowhere near the list's ViewModel. A second copy of this preparation would be a
 * second answer to "which player, and what is next in the set" - the two would drift, and the drift
 * would only ever be visible on a watch.
 */
class PrepareWearStreamPlaybackUseCase @Inject constructor(
    private val selectedMediaManager: SelectedMediaManager,
    private val playbackSetManager: PlaybackSetManager,
    private val usageRepository: WearStreamUsageRepository,
    private val preferencesRepository: WearPreferencesRepository,
    private val passStore: WearBroadcastPassStore,
    private val resolver: WearBroadcastPlaybackResolver,
    private val watchStart: WatchWearBroadcastStartUseCase,
) {

    /**
     * Selects [channel] for playback and publishes the set to page through.
     *
     * [siblings] is the list the user was looking at, so paging stays inside it; the phone-initiated
     * path passes nothing and gets a set of one, which is exactly what it asked for.
     *
     * S2499: suspending because the home row's record is written here. Three of the four callers were
     * suspending already; the fourth wraps the tap in its screen's scope. A coroutine scope owned by
     * this use case was the alternative and was rejected - the use-case layer does not own lifetimes.
     */
    suspend operator fun invoke(
        channel: WearStreamChannel,
        siblings: List<WearStreamChannel> = emptyList(),
    ): WearStreamPlaybackTarget {
        if (channel.hasBroadcast == true) {
            return prepareBroadcast(channel)
        }
        val isVideo = channel.isVideoKind()
        val mediaFile = channel.toWearMediaFile(isVideo)

        // S2146: counted here rather than in the list's ViewModel, because this is the one point the
        // list entrance and the phone's Data Layer request already share - counting at either
        // entrance alone would make a channel opened from the phone invisible to the default order.
        // Folded, not merely normalized: the projection looks the count up by the same folded identity
        // it partitions pins by, and a station reached over http on one day and https on the next is
        // one station to the owner. Writing the un-folded form here would key a web channel's count to
        // an address the reader never asks for, so every play of it would count into nothing.
        recordHistory(channel)
        select(mediaFile, channel.url, streamChannelUrl = normalizeWearStreamUrl(channel.url))

        // Same kind only: paging from a radio station into a video feed would swap the player under
        // the user mid-gesture.
        val set = siblings.filter { it.isVideoKind() == isVideo }.ifEmpty { listOf(channel) }
        val startIndex = set.indexOfFirst { it.url == channel.url }.coerceAtLeast(0)
        playbackSetManager.publish(set.map { it.toWearMediaFile(isVideo) }, startIndex)

        return WearStreamPlaybackTarget(fileId = mediaFile.id, isVideo = isVideo)
    }

    /**
     * S4261: a channel handed off with its descriptor plays by the endpoint choice of a listed broadcast (ADR-3), so
     * a watch on LTE reaches the relay rather than the phone's LAN address. The channel's URL stays its identity for
     * the count and the home row; the player gets the resolved address, which never carries the password (item M).
     */
    private suspend fun prepareBroadcast(channel: WearStreamChannel): WearStreamPlaybackTarget {
        val stored = passStore.get(channel.url)
        // S4692, LIVE-BROADCAST item S: the relay bridge opens without asking the relay, so a link whose broadcast
        // has not started would hand the player a 404; one look at the relay decides between waiting and playing.
        val waiting = WearBroadcastEndpoints.pendingUntilMs(stored?.descriptor) != null &&
            watchStart(channel.url).first() != WearBroadcastStartState.Started
        val playback = stored?.takeUnless { waiting }?.let {
            resolver.resolve(
                WearDirectoryBroadcast(
                    broadcastId = it.broadcastId,
                    deviceId = "",
                    title = channel.name,
                    mode = it.descriptor.get(KEY_MODE)?.takeIf(JsonElement::isJsonPrimitive)?.asString,
                    descriptor = it.descriptor,
                    credentials = it.pass?.let { pass -> WearBroadcastCredentials(pass.user, pass.password) },
                ),
            )
        }
        if (playback !is WearBroadcastPlayback.Playable) {
            return WearStreamPlaybackTarget(fileId = 0L, isVideo = false, unplayable = true, waitingForStart = waiting)
        }
        val mediaFile = channel.copy(url = playback.url).toWearMediaFile(playback.isVideo)
        recordHistory(channel)
        select(
            mediaFile,
            playback.url,
            playback.route,
            streamChannelUrl = normalizeWearStreamUrl(channel.url),
        )
        playbackSetManager.publish(listOf(mediaFile), 0)
        return WearStreamPlaybackTarget(fileId = mediaFile.id, isVideo = playback.isVideo)
    }

    private suspend fun recordHistory(channel: WearStreamChannel) {
        // S2146: counted here rather than in the list's ViewModel, because this is the one point the
        // list entrance and the phone's Data Layer request already share - counting at either
        // entrance alone would make a channel opened from the phone invisible to the default order.
        // Folded, not merely normalized: the projection looks the count up by the same folded identity
        // it partitions pins by, and a station reached over http on one day and https on the next is
        // one station to the owner. Writing the un-folded form here would key a web channel's count to
        // an address the reader never asks for, so every play of it would count into nothing.
        usageRepository.recordPlay(foldWearStreamIdentity(channel.url))

        // S2499: the home screen's recent row is fed from here for the same reason the play count is -
        // this is the one point the watch's channel list and the phone's open-channel request share,
        // so a channel opened from the phone reaches the row without a second writer.
        // Normalized rather than folded, unlike the count above: the shortcut is reopened by the
        // launch-target resolver, which finds the channel by the normalized spelling. A folded key
        // would need a second catalog lookup, which is a second answer to which channel this is.
        preferencesRepository.setLastUsedStream(normalizeWearStreamUrl(channel.url), channel.name)
    }

    private fun select(
        mediaFile: WearMediaFile,
        streamUri: String,
        broadcastRoute: WearBroadcastRoute? = null,
        streamChannelUrl: String,
    ) {
        selectedMediaManager.select(
            SelectedMedia(
                file = mediaFile,
                isNetworkSource = true,
                streamUri = streamUri,
                // S2039: the domain constant, not a private copy - the two agreed by value but not by
                // definition, so a change to one would not have reached the other.
                sourceId = SOURCE_ID_STREAM,
                isDirectStream = true,
                broadcastRoute = broadcastRoute,
                streamChannelUrl = streamChannelUrl,
            )
        )
    }

    private companion object {
        const val KEY_MODE = "mode"
    }
}

private const val MIME_VIDEO = "video/*"
private const val MIME_AUDIO = "audio/*"

/**
 * The one mapping from a channel to the file a player opens.
 *
 * At file level rather than private to the use case above, because S2551's ephemeral path needs the
 * same mapping and this class's own KDoc forbids a second copy - two answers to "which player, and
 * what is next in the set" drift, and the drift is only ever visible on a watch.
 */
internal fun WearStreamChannel.toWearMediaFile(isVideo: Boolean) = WearMediaFile(
    id = url.hashCode().toLong(),
    name = name,
    uri = Uri.parse(url),
    mimeType = if (isVideo) MIME_VIDEO else MIME_AUDIO,
    size = 0L,
    dateModified = 0L,
)

/**
 * A catalog row carries its kind as free text, so VIDEO and RTSP both mean "the video player". Kept
 * next to the only code that acts on it, so the two spellings can never drift apart between callers.
 */
internal fun WearStreamChannel.isVideoKind(): Boolean =
    mediaKind.equals(ClassifyWearStreamMediaKindUseCase.VIDEO, ignoreCase = true) ||
        mediaKind.equals(ClassifyWearStreamMediaKindUseCase.RTSP, ignoreCase = true)
