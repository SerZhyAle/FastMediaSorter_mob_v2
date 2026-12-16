package com.sza.fastmediasorter.ui.player.helpers

import android.os.Build
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.playback.resilience.StreamChannelOwnership
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureCode
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureDetail
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureReason
import com.sza.fastmediasorter.core.playback.resilience.StreamPlaybackSurface
import com.sza.fastmediasorter.domain.player.BroadcastEndDecision
import com.sza.fastmediasorter.domain.player.BroadcastLoopbackRefusals
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSession
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.domain.player.BroadcastReconnectBudget
import com.sza.fastmediasorter.domain.player.BroadcastRefusal
import com.sza.fastmediasorter.domain.player.BroadcastRemovalHold
import com.sza.fastmediasorter.domain.player.BroadcastStopSignal
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveBroadcastRemovalUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveLiveBroadcastSourcesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.HandleBroadcastStreamStopUseCase
import com.sza.fastmediasorter.domain.usecase.streams.RecordStreamPlayOutcomeUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ResolveBroadcastPlaybackUseCase
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.streams.StreamUnavailableDialog
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * S4444, LIVE-BROADCAST item T in the fullscreen player: a broadcast row's stop becomes the ended state with an
 * explicit reconnect, one reconnect that plays on, or a bounded lost-connection reconnect. The reconnect stays in
 * the player (ADR-3) so a broadcast that answers again does not drop fullscreen, and every reconnect resolves the
 * row from the top of its endpoint list (DEVICE-EXCHANGE 7.7) - the stored address alone may be a relay only a
 * loopback bridge can play.
 */
class PlayerBroadcastEndManager @Inject constructor(
    private val handleStop: HandleBroadcastStreamStopUseCase,
    private val recordOutcome: RecordStreamPlayOutcomeUseCase,
    private val observeRemoval: ObserveBroadcastRemovalUseCase,
    private val resolvePlayback: ResolveBroadcastPlaybackUseCase,
) : DefaultLifecycleObserver {

    private var activity: PlayerActivity? = null
    private val budget = BroadcastReconnectBudget()
    private val hold = BroadcastRemovalHold()
    private var currentPath: String? = null
    private var currentSourceId: String? = null
    private var currentBroadcastId: String? = null
    private var watchedId: String? = null
    private var removalWatch: Job? = null
    private var sourceRemovalWatch: Job? = null
    private var pending: Job? = null
    private var endedWhileInPip: BroadcastPlaybackSession? = null
    private var dialog: AlertDialog? = null

    fun bind(host: PlayerActivity) {
        activity = host
        host.lifecycle.addObserver(this)
        sourceRemovalWatch?.cancel()
        sourceRemovalWatch = host.lifecycleScope.launch {
            // CREATED rather than STARTED: removedSessions does not replay, and a channel deleted while this
            // player waits stopped in the back stack must still close it.
            host.repeatOnLifecycle(Lifecycle.State.CREATED) {
                BroadcastPlaybackSessions.removedSessions.collect { removed ->
                    val currentHost = activity ?: return@collect
                    val playingPath = currentHost._videoPlayerManager?.currentFilePath
                    val matches = removed.sourceId == currentSourceId ||
                        (currentPath != null && currentPath in removed.playedUrls) ||
                        (playingPath != null && playingPath in removed.playedUrls)
                    if (matches) {
                        Timber.i("PlayerBroadcastEndManager: channel removed while open - closing player")
                        onPipDismissed()
                        dialog?.dismiss()
                        dialog = null
                        currentHost._videoPlayerManager?.releasePlayer()
                        currentHost.finish()
                    }
                }
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        val host = activity ?: return
        if (host.isInPip()) return
        pending?.cancel()
        pending = null
    }

    override fun onDestroy(owner: LifecycleOwner) {
        val closing = activity?.isChangingConfigurations != true
        owner.lifecycle.removeObserver(this)
        pending?.cancel()
        pending = null
        removalWatch?.cancel()
        removalWatch = null
        sourceRemovalWatch?.cancel()
        sourceRemovalWatch = null
        if (closing) closeActiveBridge()
        endedWhileInPip = null
        dialog?.dismiss()
        dialog = null
        activity = null
    }

    /** The user dismissed the PiP window with its close button: cancel watches/retries and close the bridge. */
    fun onPipDismissed() {
        endedWhileInPip = null
        pending?.cancel()
        pending = null
        removalWatch?.cancel()
        removalWatch = null
        watchedId = null
        closeActiveBridge()
    }

    /** The user expanded PiP back to fullscreen: show an ended dialog that was deferred while in PiP. */
    fun onPipExpanded(host: PlayerActivity) {
        val session = endedWhileInPip ?: return
        endedWhileInPip = null
        showEndedDialog(host, session)
    }

    /**
     * A stream reached READY: a broadcast row refills its reconnect budget and watches the directory. A removal seen
     * while it delivers is only held (item U).
     */
    fun onReady(path: String) {
        val session = BroadcastPlaybackSessions.forUrl(path) ?: return
        rememberActiveSession(path, session)
        endedWhileInPip = null
        budget.reset()
        val id = session.broadcastId
        val host = activity
        if (host != null && id != null && id != watchedId) {
            watchedId = id
            hold.reset()
            removalWatch?.cancel()
            removalWatch = host.collectOnLifecycle(observeRemoval(id, session.entryKey)) { removed ->
                val readNow = hold.onDirectory(removed)
                if (readNow) {
                    currentPath?.let { playing -> onStreamStopped(playing, BroadcastStopSignal.DirectoryRemoved) }
                }
            }
        }
        hold.onDelivering()
    }

    /** True when [path] is a broadcast row and its stop is handled here; false leaves it to the caller. */
    fun onStreamStopped(path: String, stopSignal: BroadcastStopSignal): Boolean {
        val session = BroadcastPlaybackSessions.forUrl(path)
        val host = activity
        if (session == null || host == null) return false
        rememberActiveSession(path, session)
        val signal = hold.atStop(stopSignal)
        Timber.i("PlayerBroadcastEndManager: broadcast stopped - %s (reported %s)", signal, stopSignal)
        pending?.cancel()
        pending = host.lifecycleScope.launch {
            when (val decision = handleStop(session, signal)) {
                BroadcastEndDecision.Ended -> showEnded(host, session)
                is BroadcastEndDecision.Reconnect -> play(host, session, decision.url)
                BroadcastEndDecision.LostConnection -> retryOrAsk(host, session)
            }
        }
        return true
    }

    /**
     * When a loopback exchange broadcast drops into buffering after the directory already removed it, stop waiting
     * for the stall watchdog and show the ended dialog at once. LAN playback keeps item U continuity.
     */
    fun onBuffering(path: String) {
        if (!hold.isRemoved || !BroadcastLoopbackRefusals.isLoopbackUrl(path)) return
        if (pending?.isActive == true || BroadcastPlaybackSessions.forUrl(path) == null) return
        Timber.i("PlayerBroadcastEndManager: loopback broadcast buffering after directory removal - ended")
        onStreamStopped(path, BroadcastStopSignal.DirectoryRemoved)
    }

    /**
     * True when [path] is a broadcast row whose failure outlived the retry ladder or was refused by its proxy.
     * Final refusals show plain words at once; ended broadcasts and held directory removals show the ended dialog.
     */
    fun onFailureSurfaced(path: String, error: Throwable? = null): Boolean {
        val session = BroadcastPlaybackSessions.forUrl(path)
        val host = activity
        if (session == null || host == null) return false
        rememberActiveSession(path, session)
        pending?.cancel()
        val refusal = BroadcastLoopbackRefusals.refusalOf(path, error)
        when {
            refusal == BroadcastRefusal.NO_PLACE_LEFT -> showNoPlaceLeft(host, session)
            refusal == BroadcastRefusal.UNTRUSTED_CONNECTION -> showUntrusted(host)
            refusal == BroadcastRefusal.ENDED || hold.atFailure() -> {
                Timber.i("PlayerBroadcastEndManager: broadcast failed as ended (refusal=%s)", refusal)
                pending = host.lifecycleScope.launch { showEnded(host, session) }
            }
            else -> pending = host.lifecycleScope.launch { checkBeforeUnavailable(host, session) }
        }
        return true
    }

    private suspend fun checkBeforeUnavailable(host: PlayerActivity, session: BroadcastPlaybackSession) {
        when (handleStop(session, BroadcastStopSignal.HttpStatus(null))) {
            BroadcastEndDecision.Ended -> showEnded(host, session)
            else -> showUnavailable(host, session)
        }
    }

    private fun showNoPlaceLeft(host: PlayerActivity, session: BroadcastPlaybackSession) {
        host._videoPlayerManager?.pause()
        if (host.isInPip()) return
        dialog?.dismiss()
        dialog = StreamUnavailableDialog.showBroadcastRefusal(
            activity = host,
            messageRes = R.string.stream_broadcast_no_place_left,
            onRetry = {
                budget.reset()
                pending = host.lifecycleScope.launch {
                    val url = handleStop.reconnect(session)
                    if (url != null) play(host, session, url) else showNoPlaceLeft(host, session)
                }
            },
            onDismiss = { host.finish() },
        )
    }

    private fun showUntrusted(host: PlayerActivity) {
        host._videoPlayerManager?.pause()
        if (host.isInPip()) return
        dialog?.dismiss()
        dialog = StreamUnavailableDialog.showBroadcastRefusal(
            activity = host,
            messageRes = R.string.stream_broadcast_untrusted,
            onDismiss = { host.finish() },
        )
    }

    private suspend fun retryOrAsk(host: PlayerActivity, session: BroadcastPlaybackSession) {
        if (budget.tryConsume()) {
            delay(budget.delayMs())
            val url = handleStop.reconnect(session)
            if (url != null) play(host, session, url) else retryOrAsk(host, session)
        } else {
            showUnavailable(host, session)
        }
    }

    private fun play(host: PlayerActivity, session: BroadcastPlaybackSession, url: String) {
        dialog?.dismiss()
        endedWhileInPip = null
        BroadcastPlaybackSessions.register(url, session.source)
        rememberActiveSession(url, session)
        host.playVideo(url)
    }

    private suspend fun showEnded(host: PlayerActivity, session: BroadcastPlaybackSession) {
        // The ended broadcast stays ended: a later directory removal must not raise the same dialog again. A reconnect
        // that plays re-arms the watch on its READY.
        removalWatch?.cancel()
        watchedId = null
        recordOutcome.recordPlayEnded(session.source.id)
        // Release the player rather than merely pausing so no active loader or retry loop can outlive the end.
        host._videoPlayerManager?.releasePlayer()
        closeActiveBridge(session.broadcastId)
        if (host.isInPip()) {
            endedWhileInPip = session
            return
        }
        showEndedDialog(host, session)
    }

    private fun showEndedDialog(host: PlayerActivity, session: BroadcastPlaybackSession) {
        dialog?.dismiss()
        dialog = StreamUnavailableDialog.showEnded(
            activity = host,
            channelTitle = session.source.title,
            removable = !session.isLiveRow(),
            onReconnect = { reconnectOnRequest(host, session) },
            onRemove = { removeAndLeave(host, session) },
            onDismiss = { host.finish() },
        )
    }

    private fun rememberActiveSession(path: String, session: BroadcastPlaybackSession) {
        currentPath = path
        currentSourceId = session.source.id
        currentBroadcastId = session.broadcastId
    }

    private fun closeActiveBridge(broadcastId: String? = currentBroadcastId) {
        currentPath?.let(resolvePlayback::closeBridgeOf)
        broadcastId?.let(resolvePlayback::closeBridgesForBroadcast)
    }

    private fun showUnavailable(host: PlayerActivity, session: BroadcastPlaybackSession) {
        host._videoPlayerManager?.pause()
        if (host.isInPip()) return
        dialog?.dismiss()
        dialog = StreamUnavailableDialog.show(
            activity = host,
            request = StreamUnavailableDialog.Request(
                channelTitle = session.source.title,
                url = session.source.url,
                surface = StreamPlaybackSurface.FULL_SCREEN,
                ownership = StreamChannelOwnership.of(session.source.sourceOrigin),
                offline = false,
                detail = StreamFailureDetail(
                    reason = StreamFailureReason.UNREACHABLE,
                    code = StreamFailureCode.UNREACHABLE,
                ),
                onRetry = {
                    budget.reset()
                    pending = host.lifecycleScope.launch { retryOrAsk(host, session) }
                },
                onDeleteConfirmed = { removeAndLeave(host, session) },
                onKeep = { host.finish() },
            ),
        )
    }

    private fun reconnectOnRequest(host: PlayerActivity, session: BroadcastPlaybackSession) {
        pending = host.lifecycleScope.launch {
            val url = handleStop.reconnect(session)
            if (url != null) play(host, session, url) else showEnded(host, session)
        }
    }

    private fun removeAndLeave(host: PlayerActivity, session: BroadcastPlaybackSession) {
        host.viewModel.removeStreamSource(session.source)
        host.finish()
    }

    // A picture-in-picture window has no room for a dialog; the paused frame stays, as for a stream failure.
    private fun PlayerActivity.isInPip(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

    private fun BroadcastPlaybackSession.isLiveRow(): Boolean =
        source.id.startsWith(ObserveLiveBroadcastSourcesUseCase.ID_PREFIX)
}
