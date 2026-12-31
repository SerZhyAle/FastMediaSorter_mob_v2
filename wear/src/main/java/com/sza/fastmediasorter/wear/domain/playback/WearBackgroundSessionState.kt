package com.sza.fastmediasorter.wear.domain.playback

import com.sza.fastmediasorter.wear.domain.model.WearBroadcastRoute
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the playback service is playing while no screen is watching it.
 *
 * @param fileId the file the screen handed over, so a screen reopened on the same file recognises its
 *   own session and one reopened on another file knows it is looking at somebody else's.
 * @param broadcastRoute S4902: the broadcast endpoint being played, so the service can walk on from it and a
 *   returning screen follows the endpoint the service moved to; null for anything that is not a broadcast.
 * @param networkSourceId FMSAND-5579: network source id for SMB/FTP/SFTP file sets so the returning screen can
 *   restore paging and open the track if it returned while the service was still awaiting the first bytes.
 * @param elapsedCarry FMSAND-6099: listening time of a live source before the service's player started; null
 *   for a seekable item, whose [positionMs] is the whole answer.
 */
data class WearBackgroundSession(
    val fileId: Long,
    val mediaUri: String,
    val streamMediaKind: String?,
    val positionMs: Long,
    val isPlaying: Boolean,
    val broadcastRoute: WearBroadcastRoute? = null,
    val networkSourceId: String? = null,
    val streamChannelUrl: String? = null,
    val elapsedCarry: WearElapsedCarry? = null,
)

/** S4902: a broadcast handed to the service, and whether it sounded since its last failure (item DY). */
class WearHandedBroadcast(val mediaUri: String, val route: WearBroadcastRoute, val played: Boolean)

/**
 * S2166: the one place the service says what it is playing, so a returning screen can resume that
 * session instead of preparing a second player on the same track (strategic goal 5).
 *
 * It carries a description, never the player: strategic §7 names two owners of one player as the
 * defect to design against, and a handle passed between them is exactly how that happens.
 */
@Singleton
class WearBackgroundSessionState @Inject constructor() {

    private val _session = MutableStateFlow<WearBackgroundSession?>(null)
    val session: StateFlow<WearBackgroundSession?> = _session.asStateFlow()

    /**
     * S4902: the start intent cannot carry a broadcast route - its record holds the descriptor and the account's
     * password - so the screen leaves it here right before the start and the service takes it on arrival.
     */
    private var handedBroadcast: WearHandedBroadcast? = null

    fun start(session: WearBackgroundSession) {
        _session.value = session
    }

    fun updateProgress(positionMs: Long, isPlaying: Boolean) {
        _session.update { it?.copy(positionMs = positionMs, isPlaying = isPlaying) }
    }

    /** S4902: the service walked to another endpoint of the same broadcast. */
    fun moveBroadcast(mediaUri: String, route: WearBroadcastRoute) {
        _session.update { it?.copy(mediaUri = mediaUri, broadcastRoute = route) }
    }

    /**
     * [playedBroadcastId] is the broadcast that sounded since its last failure; it counts as played only when it is
     * the routed one. A refused start leaves the pair here, so it is kept with its [mediaUri] and a start of any
     * other item - a cast, a file - never inherits it.
     */
    @Synchronized
    fun handOffBroadcast(mediaUri: String, route: WearBroadcastRoute?, playedBroadcastId: String?) {
        handedBroadcast = route?.let {
            WearHandedBroadcast(mediaUri, it, played = playedBroadcastId == it.record.broadcastId)
        }
    }

    @Synchronized
    fun takeHandedBroadcast(mediaUri: String): WearHandedBroadcast? =
        handedBroadcast.also { handedBroadcast = null }?.takeIf { it.mediaUri == mediaUri }

    fun clear() {
        _session.value = null
    }
}
