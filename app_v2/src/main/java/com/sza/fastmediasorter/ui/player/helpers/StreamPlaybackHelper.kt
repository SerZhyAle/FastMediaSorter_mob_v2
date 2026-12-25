package com.sza.fastmediasorter.ui.player.helpers

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.extractor.metadata.icy.IcyHeaders
import androidx.media3.extractor.metadata.icy.IcyInfo
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.playback.BroadcastLiveBufferProfile
import com.sza.fastmediasorter.core.playback.BroadcastLiveEdgeCatchUpController
import com.sza.fastmediasorter.core.playback.RadioStreamBufferConfig
import com.sza.fastmediasorter.core.playback.StreamPlaybackFailureReader
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureClass
import com.sza.fastmediasorter.core.playback.resilience.StreamVideoFailure
import com.sza.fastmediasorter.core.playback.resilience.StreamVideoRetryDecision
import com.sza.fastmediasorter.core.playback.resilience.StreamVideoRetryPolicy
import com.sza.fastmediasorter.di.PlayerStreamPlaybackEntryPoint
import com.sza.fastmediasorter.di.StreamQualityMemoryEntryPoint
import com.sza.fastmediasorter.domain.player.BroadcastLoopbackRefusals
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackPairs
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.domain.player.BroadcastRefusal
import com.sza.fastmediasorter.domain.player.BroadcastStopSignal
import com.sza.fastmediasorter.domain.streams.StreamAddressSchemes
import com.sza.fastmediasorter.domain.usecase.streams.ResolveBroadcastPlaybackUseCase.Playback
import com.sza.fastmediasorter.ui.player.VideoPlayerManager
import com.sza.fastmediasorter.ui.player.VideoTrackSelectionManager
import com.sza.fastmediasorter.util.applicationScope
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

// S4258: a protected broadcast's pair reaches the RTSP source only, never the path, which is logged and shown.
// S4444: a broadcast row notices its end sooner than the library's 8 s silence; the after-end check absorbs a jitter.
private fun VideoPlayerManager.rtspSourceFor(path: String, dataSourceFactory: DataSource.Factory) =
    streamProtocolSupport.createRtspMediaSource(
        Uri.parse(BroadcastPlaybackPairs.withRtspUserInfo(URI(path)).toString()),
        dataSourceFactory,
        BROADCAST_RTSP_TIMEOUT_MS.takeIf { BroadcastPlaybackSessions.forUrl(path) != null },
    )

/**
 * Internet-stream playback: progressive http(s) audio/video, HLS/DASH VOD (auto-detected where the
 * Media3 modules are on the classpath), and RTSP (RTP-over-RTSP/TCP) behind the flavor-gated
 * [VideoPlayerManager.streamProtocolSupport].
 *
 * Extension function on [VideoPlayerManager] - kept out of the orchestrator file to stay clear of
 * the per-file CFG/LOC ceiling, mirroring the other `play*Video` helpers.
 *
 * For live HLS/DASH the buffer is kept modest and the player carries a [MediaItem.LiveConfiguration]
 * so it tracks the live edge: an oversized backlog only pins the playhead next to the expiring segment
 * and provokes more `BehindLiveWindow` drops. Recoverable failures - a routine live-edge desync
 * (`BehindLiveWindow`) or a transient network drop - are healed silently by re-anchoring to the live
 * edge and re-preparing within a bounded retry budget, instead of surfacing the "channel unavailable"
 * dialog. RTSP on a flavor without the module surfaces an explicit message instead of silently failing.
 */
@UnstableApi
internal suspend fun VideoPlayerManager.playStreamVideo(requestedPath: String, playWhenReady: Boolean = true) {
    // Setup runs inside the tracked load; cancelling it here would abort the replacement.
    releasePlayer(cancelPendingLoad = false)

    val resolved = resolveStreamPath(requestedPath) ?: return
    val path = resolved.url
    val liveBufferProfile = liveBufferProfileFor(resolved)

    // S0936: a fresh playback session starts with a full watchdog-recovery window, and a stale
    // "reconnecting" flag must not leak a RECONNECTING label into the new stream's first buffering.
    streamWatchdogRecoveryWindow.clear()
    streamWatchdogReconnecting = false

    val isRtsp = StreamAddressSchemes.isRtsp(path)
    val dataSourceFactory = StreamDataSourceFactoryProvider.create(context)

    // RTSP lives behind the flavor-gated interface; null means this build (lite/photos) lacks the module.
    val rtspSource = if (isRtsp) rtspSourceFor(path, dataSourceFactory) else null
    if (isRtsp && rtspSource == null) {
        Timber.i("VideoPlayerManager.playStreamVideo: RTSP unsupported in this build - path=%s", path)
        playerCallback.showError(context.getString(R.string.streams_error_unsupported_in_build))
        return
    }

    // S0688: bandwidth-adaptive buffer. A shared BandwidthMeter feeds both the player (so the http data
    // source measures live throughput) and the load control, which widens the steady cushion on a weak
    // link and tightens it back on a healthy one. Live content stays clamped to the proven S0685 live-safe
    // depth so live-edge tracking (S0634) cannot regress; only non-live streams get the deepening. The
    // start/post-rebuffer thresholds keep the S0685 values. Radio plays on a separate audio player and
    // never reaches this control, so no radio-vs-live split applies here (S0689 archived as obsolete).
    val bandwidthMeter = DefaultBandwidthMeter.Builder(context).build()
    // Live broadcasts follow their resolved endpoint's targetLatencyMs instead of the 2.5 s / 8 s catalog cushion.
    val loadControl = liveBufferProfile?.createLoadControl()
        ?: BandwidthAdaptiveLoadControl.create(bandwidthMeter)

    val audioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .build()

    // Local to this open, so the next one starts hardware-first again (STREAM-BANK 06 §5.3.1).
    val preferSoftwareVideo = AtomicBoolean(false)
    val builder = ExoPlayer.Builder(context)
        .setLoadControl(loadControl)
        .setBandwidthMeter(bandwidthMeter)
        .setAudioAttributes(audioAttributes, true)
        // S1125: same renderers profile as every other playback path (decoder fallback ON + extension
        // PREFER). The stream path historically built the default factory (fallback off), so a hardware
        // decoder init failure surfaced "channel unavailable" instead of retrying another decoder.
        .setRenderersFactory(createPlaybackRenderersFactory(context, preferSoftwareVideo::get))
    // S1128: explicit track selector on the http(s) branch so repeated stalls can cap the video ceiling
    // one rendition down (the built-in ABR reacts to bandwidth only, not to a CPU-decode bottleneck).
    // RTSP has no HLS/DASH rendition ladder, so it keeps the implicit default selector.
    val trackSelector = if (!isRtsp) DefaultTrackSelector(context) else null
    if (!isRtsp) {
        // http(s): let the core auto-detect progressive / HLS / DASH (segmented resolves only where the modules exist).
        // S1512: the same loader policy the audio paths use. Without it the video session ran the stock
        // policy, so the first segment error reached the player and the whole session was rebuilt by the
        // application ladder - while radio on the same network merely paused and resumed.
        builder.setMediaSourceFactory(
            DefaultMediaSourceFactory(context)
                .setDataSourceFactory(dataSourceFactory)
                .setLoadErrorHandlingPolicy(RadioStreamBufferConfig.createLoadErrorHandlingPolicy(context))
        )
        trackSelector?.let { builder.setTrackSelector(it) }
    }

    val player = builder.build()
    // READY callbacks can apply video settings before playVideo returns from this helper.
    activeSourceIsStream = true
    exoPlayer = player
    // S1128: quality step-down policy for this http(s) session, fed by onTracksChanged (rendition
    // inventory) and the post-first-frame stall signal below; applies its cap through trackSelector.
    activeStreamTrackSelector = trackSelector
    activeStreamStepDownController = if (!isRtsp) StreamQualityStepDownController() else null
    activeBroadcastCatchUpController = liveBufferProfile?.let(::BroadcastLiveEdgeCatchUpController)
    // S0893: BandwidthAdaptiveLoadControl (this file's loadControl) is not itself a Player.Listener -
    // only the per-stream listener needs tracking here so release()/onDestroy() can remove it.
    val streamListener = streamPlaybackListener(path, player, preferSoftwareVideo, liveBufferProfile != null)
    player.addListener(streamListener)
    activeExtraPlayerListener = streamListener
    // S1127: attach the diagnostics AnalyticsListener alongside the stream listener; tracked on the manager
    // so both teardown paths (releasePlayer/onDestroy) remove it symmetrically and log the session summary.
    val diagnostics = StreamPlaybackDiagnostics { android.os.SystemClock.elapsedRealtime() }
    val analyticsListener = StreamDiagnosticsAnalyticsListener(path, diagnostics)
    player.addAnalyticsListener(analyticsListener)
    activeStreamAnalyticsListener = analyticsListener
    activeStreamDiagnostics = diagnostics
    // S1510: the periodic half of the same diagnostics. Started here and stopped in
    // releaseStreamDiagnostics, so it lives exactly as long as the listener above and can never tick
    // against a released player. The bandwidth meter and the player are read through this closure
    // rather than stored as fields - they are already session-scoped by being captured here.
    activeStreamStatsSampler = startStreamStatsSampler(player, analyticsListener, bandwidthMeter, path)
    currentPlayerView?.player = player

    if (isRtsp) {
        player.setMediaSource(rtspSource!!)
    } else {
        // LiveConfiguration is honoured only when the content is actually live (ignored for VOD/radio),
        // so it is safe to attach unconditionally on the auto-detected http(s) branch.
        val liveConfiguration = buildStreamLiveConfiguration(liveBufferProfile)
        player.setMediaItem(MediaItem.Builder().setUri(Uri.parse(path)).setLiveConfiguration(liveConfiguration).build())
    }
    // S1144 (ADR-4/ADR-6): seat the channel's remembered track languages before prepare so the first
    // track selection already honours them; null leaves the global default in charge. This function is
    // already suspending, so the DAO read needs no extra scope.
    trackSelectionManager.channelPreference = streamTrackPreferenceUseCase.read(requestedPath)
    // S1511: the ceiling this channel settled on last time. Read here, where suspending is free, because
    // the only place it can be applied - the rendition inventory - runs inside a Media3 callback. RTSP has
    // no ladder, so it has nothing to remember.
    activeStreamMemoryPath = if (isRtsp) null else requestedPath
    activeStreamQualityMemory = if (isRtsp) null else readStreamQualityMemory(requestedPath)
    // S1144 (phase 04): stream-wide defaults sit under the per-channel pick and over the generic
    // player settings, so both are seated together and cleared together in playVideo.
    val streamSettings = settingsRepository.getSettings().first()
    trackSelectionManager.streamDefaults = VideoTrackSelectionManager.StreamDefaults(
        audioIso = streamSettings.streamsDefaultAudioLanguage.isoCodeOrNull(),
        subtitleIso = streamSettings.streamsDefaultSubtitleLanguage.isoCodeOrNull()
    )
    // S1127: open the time-to-first-frame window exactly at prepare, so TTFF excludes setup work above.
    diagnostics.onPrepared()
    // A user Retry from the unavailable dialog lands here through playVideo, so this is the one place a
    // new first connection begins; the watchdog's re-anchor and the error ladder re-prepare inside a session.
    streamStallRule.beginPlaybackSession()
    BroadcastLoopbackRefusals.clearForUrl(path)
    player.prepare()
    player.playWhenReady = playWhenReady
    Timber.i(
        "VideoPlayerManager.playStreamVideo: prepared %s (rtsp=%s, broadcastTargetMs=%s)",
        path,
        isRtsp,
        liveBufferProfile?.effectiveTargetMs,
    )
}

private fun liveBufferProfileFor(resolved: Playback.Playable): BroadcastLiveBufferProfile? {
    val targetLatencyMs = resolved.targetLatencyMs
        ?: BroadcastPlaybackSessions.forUrl(resolved.url)?.targetLatencyMs
    return targetLatencyMs?.let(BroadcastLiveBufferProfile::forTargetLatencyMs)
}

// Live broadcasts follow their endpoint's targetLatencyMs; ordinary channels keep the 10 s live target.
private fun buildStreamLiveConfiguration(
    liveBufferProfile: BroadcastLiveBufferProfile?,
): MediaItem.LiveConfiguration = liveBufferProfile?.createLiveConfiguration()
    ?: MediaItem.LiveConfiguration.Builder()
        .setTargetOffsetMs(DEFAULT_LIVE_TARGET_OFFSET_MS)
        .setMinOffsetMs(DEFAULT_LIVE_MIN_OFFSET_MS)
        .setMaxOffsetMs(DEFAULT_LIVE_MAX_OFFSET_MS)
        .setMinPlaybackSpeed(BroadcastLiveBufferProfile.NORMAL_PLAYBACK_SPEED)
        .setMaxPlaybackSpeed(BroadcastLiveBufferProfile.NORMAL_PLAYBACK_SPEED)
        .build()

// The tracked load owns resolution, so rapid navigation cancels the previous endpoint walk.
private suspend fun VideoPlayerManager.resolveStreamPath(requestedPath: String): Playback.Playable? {
    val playback = EntryPointAccessors.fromApplication(
        context.applicationContext,
        PlayerStreamPlaybackEntryPoint::class.java,
    ).resolvePlayerStreamUseCase()(requestedPath)
    if (playback is Playback.Playable) return playback
    val message = when (playback) {
        is Playback.TrustRefused -> context.getString(R.string.stream_broadcast_untrusted)
        is Playback.NotStarted -> context.getString(R.string.stream_broadcast_wait_title)
        Playback.Expired -> context.getString(R.string.stream_broadcast_link_expired)
        else -> context.getString(R.string.stream_broadcast_ended)
    }
    playerCallback.onBuffering(false)
    playerCallback.showError(message)
    return null
}

/**
 * S1511: the quality-memory dependencies, resolved from the Hilt graph rather than handed down from the
 * host. `VideoPlayerManager` is constructed by hand, and the bundle route its other stream dependency
 * takes ends in `PlayerActivity` - where a new domain-layer field injection is what CLAUDE.md Rule 3
 * forbids. Resolution is a map lookup on the singleton component, and the callers here run once per
 * session or once per five-second tick.
 */
private fun VideoPlayerManager.streamQualityMemoryEntryPoint(): StreamQualityMemoryEntryPoint =
    EntryPointAccessors.fromApplication(
        context.applicationContext,
        StreamQualityMemoryEntryPoint::class.java,
    )

/**
 * S1511: the stored rung for [path], translated into the shape the policy speaks. Null when the channel
 * has never settled anywhere, which leaves the ceiling at the top exactly as before this ticket.
 */
private suspend fun VideoPlayerManager.readStreamQualityMemory(
    path: String,
): StreamQualityStepDownController.Memory? =
    streamQualityMemoryEntryPoint().getStreamQualityMemoryUseCase()(path)?.let { stored ->
        StreamQualityStepDownController.Memory(
            rung = StreamQualityStepDownController.Rendition(
                widthPx = stored.ceilingWidthPx,
                heightPx = stored.ceilingHeightPx,
                bitrateBps = stored.rungBitrateBps,
            ),
            probeFailures = stored.probeFailureCount,
        )
    }

/** Cancels and rearms the one-shot frame capture owned by the current stream session. */
internal fun VideoPlayerManager.resetStreamFrameCapture() {
    streamFrameCaptureJob?.cancel()
    streamFrameCaptureJob = null
    streamFrameCaptureAttempted = false
}

/**
 * S1510: builds and starts the session's periodic sampler.
 *
 * The three sources are passed in rather than read from manager fields because all three are already
 * session-scoped locals in [playStreamVideo]; capturing them in the reading closure is what ties the
 * sampler's readings to exactly the session that created it.
 */
@UnstableApi
private fun VideoPlayerManager.startStreamStatsSampler(
    player: ExoPlayer,
    analyticsListener: StreamDiagnosticsAnalyticsListener,
    bandwidthMeter: DefaultBandwidthMeter,
    path: String,
): StreamStatsSampler = StreamStatsSampler(
    scope = managerScope,
    intervalMs = StreamStatsSampler.SAMPLE_INTERVAL_MS,
    readSample = {
        // S1511 (ADR-3): the probe schedule rides this tick instead of arming a timer of its own - the
        // tick already starts and stops on the stream session's own boundaries.
        evaluateStreamQualityProbe(path)
        evaluateBroadcastLiveEdgeCatchUp(player)
        val format = player.videoFormat
        StreamStatsSample(
            atMs = android.os.SystemClock.elapsedRealtime(),
            renderedFrames = analyticsListener.renderedFrames(),
            bitrateEstimateBps = bandwidthMeter.bitrateEstimate,
            width = format?.width ?: 0,
            height = format?.height ?: 0,
            formatBitrateBps = format?.bitrate ?: 0,
        )
    },
).also { it.start() }

/**
 * S1127: detach the stream diagnostics AnalyticsListener and log the one-line session summary.
 * Symmetric with the add in [playStreamVideo]. Called from both `VideoPlayerLifecycleHelper`
 * teardown paths (releasePlayer / onDestroy). The per-stream Player.Listener added alongside it is
 * released cross-file, through `manager.activeExtraPlayerListener`, so this file reads as one
 * unbalanced add to the per-file symmetry gate - that residue is deliberate and sits in the gate
 * baseline (S1815).
 */
@UnstableApi
internal fun VideoPlayerManager.releaseStreamDiagnostics(player: ExoPlayer) {
    activeStreamAnalyticsListener?.let { player.removeAnalyticsListener(it) }
    activeStreamDiagnostics?.let { Timber.i("Stream session: %s", it.summary()) }
    // S1510: stopped on the same edge that removes the listener - the sampler holds the player through
    // its reading closure, so an unstopped one would both leak it and log about a session that ended.
    activeStreamStatsSampler?.stop()
    activeStreamStatsSampler = null
    stopBroadcastCatchUpMonitor()
    activeBroadcastCatchUpController = null
    activeStreamAnalyticsListener = null
    activeStreamDiagnostics = null
    // S1128: the track selector and step-down policy are plain per-session fields (not listeners), so
    // teardown just drops the references alongside the diagnostics they share a lifecycle with.
    activeStreamTrackSelector = null
    activeStreamStepDownController = null
    // S1511: the session's copy of the memory goes with them; the persisted row is what carries forward.
    activeStreamQualityMemory = null
    activeStreamMemoryPath = null
}

/**
 * S1128: reads the video rendition ladder from Media3 [Tracks] into the session's step-down policy. Runs
 * once per session: applying a quality cap re-fires `onTracksChanged` with the SAME (full) ladder but a
 * changed selection, and re-inventorying would reset the ceiling index and undo the step-down bookkeeping,
 * so a second call while the ladder is already populated is a no-op. A rendition needs a real size; its
 * bitrate may be unknown (`Format.NO_VALUE`) and is passed through for the controller to handle. An empty
 * result (a mid-transition audio-only track set) is ignored so it never clobbers a good ladder.
 */
@UnstableApi
private fun VideoPlayerManager.inventoryStreamRenditions(tracks: Tracks, path: String) {
    // Skip when there is no controller (RTSP) or the ladder is already populated (the once-per-session
    // guard - see the KDoc): applying a cap re-fires onTracksChanged and re-inventory would reset the ceiling.
    val controller = activeStreamStepDownController?.takeIf { it.renditionCount == 0 } ?: return
    val renditions = mutableListOf<StreamQualityStepDownController.Rendition>()
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_VIDEO) continue
        val mediaGroup = group.mediaTrackGroup
        for (i in 0 until mediaGroup.length) {
            val format = mediaGroup.getFormat(i)
            if (format.width <= 0 || format.height <= 0) continue
            renditions += StreamQualityStepDownController.Rendition(format.width, format.height, format.bitrate)
        }
    }
    if (renditions.isEmpty()) return
    // S1511: the remembered rung is consumed here, the single moment the ladder is known (strategic Q1).
    val remembered = activeStreamQualityMemory
    val adopted = controller.setRenditions(renditions, remembered)
    Timber.i(
        "Stream quality: renditions=%d single=%b path=%s",
        controller.renditionCount,
        controller.isSingleQuality,
        path,
    )
    logStreamQualityRestore(remembered, adopted, path)
}

/**
 * S1511: says which of the three restore outcomes happened, in three distinguishable lines. A remembered
 * rung that this ladder no longer offers and one that was adopted verbatim must not read alike in an
 * archive, because the first means the source re-encoded and the second means the memory did its job.
 */
private fun logStreamQualityRestore(
    remembered: StreamQualityStepDownController.Memory?,
    adopted: StreamQualityStepDownController.Rendition?,
    path: String,
) {
    if (remembered == null || adopted == null) return
    val rung = remembered.rung
    val message = when {
        adopted.bitrateBps == rung.bitrateBps ->
            "Stream quality: adopted remembered rung %dx%d @%dbps (failures=%d) path=%s"
        else ->
            "Stream quality: remembered rung %dx%d @%dbps is not on this ladder (failures=%d) path=%s"
    }
    Timber.i(message, rung.widthPx, rung.heightPx, rung.bitrateBps, remembered.probeFailures, path)
    if (adopted.bitrateBps != rung.bitrateBps) {
        Timber.i(
            "Stream quality: ceiling fell back to %dx%d @%dbps path=%s",
            adopted.widthPx,
            adopted.heightPx,
            adopted.bitrateBps,
            path,
        )
    }
}

/**
 * S1128: on a resolved stall, ask the step-down policy for a lower ceiling and, if it returns one, cap the
 * track selector so ABR cannot climb back into the stalling rendition. No-op when the policy declines
 * (single-quality, already at the floor, or the stall threshold is not yet reached).
 *
 * S1508: the policy ages stalls out of a decay window, so it is fed `elapsedRealtime` and not wall-clock
 * time - an NTP correction or a manual clock change mid-session would otherwise either expire live stalls
 * or freeze the window open, which is the session-lifetime counter the window replaced.
 */
@UnstableApi
private fun VideoPlayerManager.applyStreamQualityStepDown(path: String) {
    // S1514: the rendition the engine actually settled on, read straight off the player. No new listener
    // is needed for it - the fourth candidate in the ticket asked whether onTracksChanged already carried
    // the signal, and the answer turned out to be simpler still: ExoPlayer reports the current video
    // format directly, in one call, with no subscription to keep in sync.
    val playing = playingStreamRendition()
    val controller = activeStreamStepDownController ?: return
    // S1511: a stall arriving while a probe is open is that probe's verdict, and the controller answers
    // by restoring the ceiling rather than stepping below it. Which of the two happened is unreadable
    // afterwards, so it is captured before the call.
    val failedProbe = controller.isProbeOpen
    val cap = controller.onReady(SystemClock.elapsedRealtime(), playing) ?: return
    applyStreamQualityCap(cap)
    // S1514: both numbers, because they are different numbers. The line used to print the ceiling alone,
    // so a step that changed nothing read exactly like one that did - the failure mode the source
    // document calls out as the worst kind of log.
    val message = if (failedProbe) {
        "Stream quality: probe failed - ceiling restored to <=%dx%d @%dbps from playing=%s path=%s"
    } else {
        "Stream quality: stepped down to <=%dx%d @%dbps from playing=%s path=%s"
    }
    Timber.i(
        message,
        cap.maxWidthPx,
        cap.maxHeightPx,
        cap.maxBitrateBps,
        playing.describe(),
        path,
    )
    persistStreamQualityMemory(controller)
}

/**
 * S1511: write what the session has learned so far, so the next open starts where this one ended.
 *
 * The snapshot is taken on the calling thread and only values travel into the coroutine: by the time the
 * write runs, the session may have been torn down and the controller nulled, and an outcome decided
 * moments before the user leaves the channel is exactly the one worth keeping. That is also why it runs on
 * the application scope rather than the manager's - the manager's dies with the session that decided it.
 */
@UnstableApi
private fun VideoPlayerManager.persistStreamQualityMemory(controller: StreamQualityStepDownController) {
    val memory = controller.memory ?: return
    val url = activeStreamMemoryPath ?: return
    val entryPoint = streamQualityMemoryEntryPoint()
    val useCase = entryPoint.recordStreamQualityMemoryUseCase()
    val atMillis = System.currentTimeMillis()
    context.applicationScope().launch {
        useCase(
            url = url,
            rungBitrateBps = memory.rung.bitrateBps,
            ceilingWidthPx = memory.rung.widthPx,
            ceilingHeightPx = memory.rung.heightPx,
            probeFailures = memory.probeFailures,
            atMillis = atMillis,
        )
    }
}

/**
 * S1514: the rendition the engine actually settled on, read straight off the player. No new listener is
 * needed for it - ExoPlayer reports the current video format directly, in one call, with no subscription
 * to keep in sync.
 *
 * S1511: the probe verdict reads it through this same function, so "what actually played" cannot come to
 * mean two different things on the two paths that judge it.
 */
@UnstableApi
private fun VideoPlayerManager.playingStreamRendition(): StreamQualityStepDownController.Rendition? =
    exoPlayer?.videoFormat?.takeIf { it.width > 0 && it.height > 0 }?.let {
        StreamQualityStepDownController.Rendition(it.width, it.height, it.bitrate)
    }

/** A rung as it appears in a log line, or `unknown` when the player reported no usable format. */
private fun StreamQualityStepDownController.Rendition?.describe(): String =
    this?.let { "${it.widthPx}x${it.heightPx}" } ?: "unknown"

/**
 * S1511: the one place a [StreamQualityStepDownController.Cap] becomes a track-selector parameter, shared
 * by the step-down and the probe (ADR-4). Both directions are the same live `setParameters` call, which is
 * what lets the probe raise the ceiling without re-preparing the media.
 */
@UnstableApi
private fun VideoPlayerManager.applyStreamQualityCap(cap: StreamQualityStepDownController.Cap) {
    val selector = activeStreamTrackSelector ?: return
    selector.setParameters(
        selector.buildUponParameters()
            .setMaxVideoSize(cap.maxWidthPx, cap.maxHeightPx)
            .setMaxVideoBitrate(cap.maxBitrateBps)
            .build(),
    )
}

/**
 * S1511: the probe half of the stats tick. Asks the policy whether the rung above the ceiling is worth
 * trying again and, when it is, performs the switch. Everything about *when* lives in the controller; what
 * lives here is only the part that needs a player.
 */
@UnstableApi
private fun VideoPlayerManager.evaluateStreamQualityProbe(path: String) {
    val controller = activeStreamStepDownController ?: return
    val nowMs = SystemClock.elapsedRealtime()
    if (controller.isProbeOpen) {
        closeStreamQualityProbe(controller, path, nowMs)
    } else if (controller.isProbeDue(nowMs)) {
        startStreamQualityProbe(controller, path, nowMs)
    }
}

/**
 * Close an open probe once it has outlived its observation window. The controller refuses to call it a
 * success unless what actually played reached the probed rung - strategic section 7 names the case where a
 * probe survives its window while the engine never climbed, which would remember a rung that rendered no
 * frame. Nothing happens here on failure: a stall is what fails a probe, and that arrives on the
 * step-down path.
 */
@UnstableApi
private fun VideoPlayerManager.closeStreamQualityProbe(
    controller: StreamQualityStepDownController,
    path: String,
    nowMs: Long,
) {
    // Read before closing: a successful close drops the probe, and with it the ceiling this names.
    val probed = controller.memory?.rung
    val playing = playingStreamRendition()
    val survived = controller.closeProbeIfSurvived(nowMs, playing)
    if (!survived) return
    Timber.i(
        "Stream quality: probe succeeded - probed=%s playing=%s path=%s",
        probed.describe(),
        playing.describe(),
        path,
    )
    persistStreamQualityMemory(controller)
}

/** Raise the ceiling one rung and say which rung it is reaching for. */
@UnstableApi
private fun VideoPlayerManager.startStreamQualityProbe(
    controller: StreamQualityStepDownController,
    path: String,
    nowMs: Long,
) {
    val cap = controller.startProbe(nowMs) ?: return
    applyStreamQualityCap(cap)
    // The probed rung is the ceiling now, so its true bitrate is readable even when the cap carries the
    // size-only sentinel a rung with no declared bandwidth produces.
    val probed = controller.memory?.rung
    Timber.i(
        "Stream quality: probing up to %dx%d @%dbps path=%s",
        cap.maxWidthPx,
        cap.maxHeightPx,
        probed?.bitrateBps ?: cap.maxBitrateBps,
        path,
    )
}

/**
 * Lean listener for the stream player: forwards buffering/ready to the UI, reads ICY radio metadata,
 * and heals recoverable failures (live-edge desync + transient network drops) by re-anchoring to the
 * live edge and re-preparing within a bounded budget before the error surfaces. Deliberately does NOT
 * reuse the full video listener (poster extraction, watch clock, decoder-failure tracking) - none of it
 * applies to a live stream and the file-poster path is wrong for a network URL.
 */
@UnstableApi
private fun VideoPlayerManager.streamPlaybackListener(
    path: String,
    sessionPlayer: ExoPlayer,
    preferSoftwareVideo: AtomicBoolean,
    hasLiveBufferProfile: Boolean,
): Player.Listener =
    object : Player.Listener {
        private val isRtsp = StreamAddressSchemes.isRtsp(path)
        private val isBroadcastSource = hasLiveBufferProfile || BroadcastPlaybackSessions.forUrl(path) != null

        // S1513: the two recovery budgets and both backoff ladders. Session-scoped like the counters
        // it replaced - a new stream starts with a full allowance because the listener is new.
        private val retryPolicy = StreamVideoRetryPolicy()

        // S0685: true while a recovery path (re-anchor / classified retry) is re-establishing the stream,
        // so the next BUFFERING is labelled "reconnecting" instead of a plain buffer fill. Set by
        // recoverAfter, cleared on a confirmed READY and on the surfacing branch of onPlayerError.
        private var reconnecting = false

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            // S5110: exclude seek-induced rebuffers from the adaptive step-down stall count.
            if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                activeStreamStepDownController?.onSeek(SystemClock.elapsedRealtime())
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playerCallback.isActivityDestroyed()) return
            // S0937: log every stream state transition so a silent stall (stuck BUFFERING with no
            // PlaybackException, so no recovery fires) shows up in a plain Timber harvest, not only a
            // full system logcat. States are low-frequency (not per-frame) - permanent Timber.d adds no
            // hot-path spam. Mirrors VideoPlayerManager.playerListener, which the stream path bypasses.
            Timber.d("Stream state=%s reconnecting=%b path=%s", streamStateLabel(playbackState), reconnecting, path)
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    // S1128 / S5110: delegate stall-episode classification to the policy controller
                    // (excludes startup fill, paused buffering, and seek-induced rebuffering).
                    activeStreamStepDownController?.onBuffering(
                        SystemClock.elapsedRealtime(),
                        sessionPlayer.playWhenReady,
                    )
                    // S0936: arm the buffering-without-ready timeout - a live stall can present as
                    // BUFFERING that never returns to READY, with no PlaybackException to recover from.
                    armStreamBufferingTimeout()
                    playerCallback.onBuffering(true)
                    // S0936: a watchdog-triggered re-prepare buffers through the manager-level flag,
                    // which this listener cannot set locally - both recovery kinds share the label.
                    playerCallback.onStreamWaitPhase(
                        if (reconnecting || streamWatchdogReconnecting) {
                            VideoPlayerManager.StreamWaitPhase.RECONNECTING
                        } else {
                            VideoPlayerManager.StreamWaitPhase.BUFFERING
                        }
                    )
                    if (BroadcastPlaybackSessions.forUrl(path) != null) {
                        playerCallback.onBroadcastBuffering(path)
                    }
                    pauseBroadcastLiveEdgeCatchUp(sessionPlayer, isBuffering = true)
                }
                Player.STATE_READY -> {
                    // Reset the recovery budgets only on a confirmed READY, never on BUFFERING: a stream
                    // that flaps buffering<->error must not silently refill its quota and spin forever.
                    retryPolicy.onReady()
                    reconnecting = false
                    // The watchdog keeps its recovery window across READY. A re-prepare reaches READY
                    // before the next poll, so resetting here would make every recovery attempt read as one.
                    streamWatchdogReconnecting = false
                    // S0936: (re)start the position-stall poll; also clears any pending
                    // buffering-timeout runnable armed above (cancelStreamStallWatchdog is called first).
                    startStreamStallWatchdog()
                    playerCallback.onBuffering(false)
                    playerCallback.onStreamWaitPhase(null)
                    playerCallback.onPlaybackReady()
                    // S1128 / S5110: notify policy of READY so genuine resolved stalls evaluate step-down
                    // and any pending seek marker is cleared. No-op on single-quality / RTSP / floor.
                    applyStreamQualityStepDown(path)
                    activeBroadcastCatchUpController?.onReady()
                    evaluateBroadcastLiveEdgeCatchUp(sessionPlayer)
                }
                Player.STATE_ENDED -> {
                    cancelStreamStallWatchdog()
                    activeStreamStepDownController?.onPlaybackReset()
                    pauseBroadcastLiveEdgeCatchUp(sessionPlayer, isBuffering = false)
                    // S4444: a live broadcast has no natural end; its stream ending is a stop to classify.
                    if (BroadcastPlaybackSessions.forUrl(path) != null) {
                        playerCallback.onBroadcastStreamStopped(path, BroadcastStopSignal.StreamEnded)
                    } else {
                        playerCallback.onPlaybackEnded()
                    }
                }
                Player.STATE_IDLE -> {
                    cancelStreamStallWatchdog()
                    activeStreamStepDownController?.onPlaybackReset()
                    pauseBroadcastLiveEdgeCatchUp(sessionPlayer, isBuffering = false)
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // S0937: pairs with the state log above - a silent stall reads as isPlaying=false while the
            // state never returns to READY, distinguishing a genuine freeze from a normal pause/buffer.
            Timber.d("Stream isPlaying=%b path=%s", isPlaying, path)
            playerCallback.onPlaybackStateChanged(isPlaying)
            if (isPlaying) {
                evaluateBroadcastLiveEdgeCatchUp(sessionPlayer)
            } else {
                pauseBroadcastLiveEdgeCatchUp(sessionPlayer, isBuffering = false)
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            // S1128: inventory the http(s) video rendition ladder into the step-down policy. A single
            // selectable video format means a single-quality media playlist - nothing to step down to.
            inventoryStreamRenditions(tracks, path)
        }

        override fun onRenderedFirstFrame() {
            activeStreamStepDownController?.onFirstFrame()
            evaluateBroadcastLiveEdgeCatchUp(sessionPlayer)
            if (streamFrameCaptureAttempted) return
            streamFrameCaptureAttempted = true
            streamFrameCaptureJob = managerScope.launch {
                delay(STREAM_FRAME_CAPTURE_DELAY_MS)
                if (exoPlayer !== sessionPlayer || currentFilePath != path) return@launch
                val playerView = currentPlayerView ?: return@launch
                val bitmap = PlayerTextureFrameCapture.capture(
                    playerView = playerView,
                    width = STREAM_FRAME_CAPTURE_WIDTH,
                    height = STREAM_FRAME_CAPTURE_HEIGHT,
                    onFailure = { failure ->
                        Timber.w(failure, "Stream frame capture skipped: %s", path)
                    },
                ) ?: return@launch
                val adopted = streamFrameIngestor?.ingest(path, bitmap) == true
                if (adopted && exoPlayer === sessionPlayer && currentFilePath == path) {
                    onStreamFrameIngested?.invoke(path)
                }
            }
        }

        override fun onMetadata(metadata: Metadata) {
            for (i in 0 until metadata.length()) {
                when (val entry = metadata.get(i)) {
                    is IcyHeaders ->
                        Timber.i(
                            "Stream ICY headers: name=%s genre=%s bitrate=%d",
                            entry.name,
                            entry.genre,
                            entry.bitrate
                        )
                    is IcyInfo -> {
                        val nowPlaying = entry.title?.takeIf { it.isNotBlank() } ?: continue
                        Timber.i("Stream ICY now-playing: %s", nowPlaying)
                        updateNowPlayingTitle(nowPlaying)
                        playerCallback.onStreamProgramName(nowPlaying)
                    }
                    else -> Unit
                }
            }
        }

        /**
         * S1513: read the failure, ask the policy, apply the answer. The ladder itself - both
         * budgets, both backoff shapes and the RTSP gate - lives in [StreamVideoRetryPolicy] and is
         * unit-tested there; what stays here is everything that needs a Player.
         */
        override fun onPlayerError(error: PlaybackException) {
            // S0895: capture the errored instance now - exoPlayer is a mutable property that can be
            // reassigned to a different file's player before the delayed recovery below fires (user
            // navigates away during the backoff window). Acting on the stale reference would yank
            // that file's already-restored position instead of recovering the stream that errored.
            val erroredPlayer = exoPlayer
            val failure = StreamVideoFailure(
                failureClass = StreamFailureClass.classify(
                    errorCode = error.errorCode,
                    httpStatus = error.httpStatusOrNull(),
                    untrustedCertificate = StreamPlaybackFailureReader.isUntrustedCertificate(error),
                ),
                errorCode = error.errorCode,
                isRtsp = isRtsp,
                isPasswordRefusal = BroadcastPlaybackPairs.isPasswordRefusal(error),
                isFinalBroadcastRefusal = BroadcastLoopbackRefusals.refusalOf(path, error) != null,
                canRetryInSoftware = !isBroadcastSource && SoftwareVideoDecoderRetry.isAvailableFor(error),
            )
            when (val decision = retryPolicy.onFailure(failure)) {
                is StreamVideoRetryDecision.ReAnchor -> {
                    Timber.w(
                        error,
                        "Stream behind live window - re-anchoring to live edge (attempt %d): %s",
                        decision.attempt,
                        path,
                    )
                    recoverAfter(erroredPlayer, decision.delayMs, reAnchorToLiveEdge = true)
                }
                is StreamVideoRetryDecision.Retry -> {
                    Timber.w(
                        error,
                        "Stream transient error - retrying in %dms (attempt %d): %s",
                        decision.delayMs,
                        decision.attempt,
                        path,
                    )
                    recoverAfter(erroredPlayer, decision.delayMs, reAnchorToLiveEdge = false)
                }
                StreamVideoRetryDecision.SoftwareDecoder -> {
                    Timber.w(error, "Hardware video decoder failed - retrying with a software decoder")
                    preferSoftwareVideo.set(true)
                    recoverAfter(erroredPlayer, delayMs = 0L, reAnchorToLiveEdge = false)
                }
                StreamVideoRetryDecision.Surface -> {
                    Timber.w(error, "Stream playback error - surfacing to user: %s", path)
                    reconnecting = false
                    playerCallback.onBuffering(false)
                    playerCallback.onStreamWaitPhase(null)
                    surfaceStreamFailure(path, error)
                }
            }
        }

        /**
         * Schedules the re-prepare the policy asked for.
         *
         * [reAnchorToLiveEdge] separates the two branches at the only point they differ. A live-edge
         * desync must seek unconditionally - a bare `prepare()` re-prepares at the same expired
         * position and fails again - while a transient failure only needs the seek when the item
         * turns out to be live, and that has to be read after the wait, off the player that is still
         * current. RTSP has no sliding window on either branch.
         */
        private fun recoverAfter(erroredPlayer: ExoPlayer?, delayMs: Long, reAnchorToLiveEdge: Boolean) {
            // S0685: flip the wait label to "reconnecting" up front so the user sees the recovery
            // even before the player re-enters BUFFERING during the re-prepare.
            reconnecting = true
            playerCallback.onStreamWaitPhase(VideoPlayerManager.StreamWaitPhase.RECONNECTING)
            managerScope.launch {
                delay(delayMs)
                // S0895: the stale-player guard - the user navigated away during the backoff, so the
                // recovery belongs to a session that no longer owns the player. Drop it.
                if (exoPlayer !== erroredPlayer) return@launch
                if (reAnchorToLiveEdge || (!isRtsp && exoPlayer?.isCurrentMediaItemLive == true)) {
                    exoPlayer?.seekToDefaultPosition()
                }
                exoPlayer?.prepare()
            }
        }
    }

/**
 * S4444, LIVE-BROADCAST item T: a broadcast row answered `404` or `410` is a stop to classify - an ended broadcast
 * answers exactly that - rather than an error to show; every other failure surfaces as before.
 */
private fun VideoPlayerManager.surfaceStreamFailure(path: String, error: PlaybackException) {
    val status = error.httpStatusOrNull()
    val endedRefusal = BroadcastLoopbackRefusals.refusalOf(path, error) == BroadcastRefusal.ENDED
    if ((endedRefusal || isBroadcastEndStatus(status)) && BroadcastPlaybackSessions.forUrl(path) != null) {
        playerCallback.onBroadcastStreamStopped(path, BroadcastStopSignal.HttpStatus(status ?: HTTP_GONE))
    } else {
        playerCallback.onPlaybackError(error)
    }
}

// A function, not a top-level val: a non-constant top-level field stops PlayerReleaseDetector treating this
// file as a facade of extension functions, and it would then demand a release() for the player built above.
private fun isBroadcastEndStatus(status: Int?): Boolean = status == HTTP_NOT_FOUND || status == HTTP_GONE

/**
 * The response code the server answered with, or null when none is on record.
 *
 * Only a bad-HTTP-status failure carries one, and only somewhere down its `cause` chain, so anything
 * else answers null without walking it. Null is not "the server was fine": the classifier reads an
 * absent status as not-retryable (S1513 ADR-4), which is exactly what the superseded status check
 * answered when it walked this same chain and found no response code in it. Which codes are then
 * worth retrying - 429 and 5xx, never a 4xx - is the classifier's call now.
 */
private fun PlaybackException.httpStatusOrNull(): Int? {
    var current: Throwable? =
        cause.takeIf { errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS }
    while (current != null) {
        val responseCode = (current as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        if (responseCode != null) {
            return responseCode
        }
        current = current.cause
    }
    return null
}

/** S0937: human-readable label for a Media3 [Player] playback state - keeps stream state logs greppable. */
private fun streamStateLabel(state: Int): String = when (state) {
    Player.STATE_IDLE -> "IDLE"
    Player.STATE_BUFFERING -> "BUFFERING"
    Player.STATE_READY -> "READY"
    Player.STATE_ENDED -> "ENDED"
    else -> "UNKNOWN($state)"
}

/**
 * Pushes the ICY now-playing title into the current item's MediaMetadata without re-buffering:
 * media3 treats a same-URI MediaItem as a metadata-only update. Best-effort - a malformed timeline
 * must not crash playback.
 */
@UnstableApi
private fun VideoPlayerManager.updateNowPlayingTitle(title: String) {
    val player = exoPlayer ?: return
    val index = player.currentMediaItemIndex
    val current = player.currentMediaItem ?: return
    try {
        val updated = current.buildUpon()
            .setMediaMetadata(
                current.mediaMetadata.buildUpon()
                    .setTitle(title)
                    .build()
            )
            .build()
        player.replaceMediaItem(index, updated)
    } catch (e: IllegalStateException) {
        Timber.w(e, "Stream now-playing metadata update skipped")
    }
}

@UnstableApi
private fun VideoPlayerManager.evaluateBroadcastLiveEdgeCatchUp(sessionPlayer: ExoPlayer) {
    if (exoPlayer !== sessionPlayer) return
    val controller = activeBroadcastCatchUpController ?: return
    val bufferedMs = sessionPlayer.totalBufferedDuration
    val decision = controller.evaluate(
        bufferedDurationMs = bufferedMs,
        isPlaying = sessionPlayer.isPlaying && sessionPlayer.playbackState == Player.STATE_READY,
        nowMs = SystemClock.elapsedRealtime(),
    )
    applyBroadcastCatchUpDecision(sessionPlayer, decision, bufferedMs, controller.profile.effectiveTargetMs)
}

@UnstableApi
private fun VideoPlayerManager.pauseBroadcastLiveEdgeCatchUp(
    sessionPlayer: ExoPlayer,
    isBuffering: Boolean,
) {
    if (exoPlayer !== sessionPlayer) return
    val controller = activeBroadcastCatchUpController ?: return
    val decision = if (isBuffering) {
        controller.onBuffering(SystemClock.elapsedRealtime())
    } else {
        controller.onNotPlaying()
    }
    applyBroadcastCatchUpDecision(
        sessionPlayer,
        decision,
        sessionPlayer.totalBufferedDuration,
        controller.profile.effectiveTargetMs,
    )
}

@UnstableApi
private fun VideoPlayerManager.applyBroadcastCatchUpDecision(
    sessionPlayer: ExoPlayer,
    decision: BroadcastLiveEdgeCatchUpController.CatchUpDecision,
    bufferedMs: Long,
    targetMs: Long,
) {
    when (decision) {
        is BroadcastLiveEdgeCatchUpController.CatchUpDecision.Engage -> {
            sessionPlayer.setPlaybackSpeed(decision.speed)
            Timber.i(
                "Broadcast live-edge catch-up: speed=%.2fx buffered=%dms target=%dms",
                decision.speed,
                bufferedMs,
                targetMs,
            )
            startBroadcastCatchUpMonitor(sessionPlayer)
        }
        BroadcastLiveEdgeCatchUpController.CatchUpDecision.SetNormal -> {
            sessionPlayer.setPlaybackSpeed(BroadcastLiveEdgeCatchUpController.NORMAL_PLAYBACK_SPEED)
            stopBroadcastCatchUpMonitor()
            Timber.i("Broadcast live-edge catch-up: normal speed buffered=%dms", bufferedMs)
        }
        BroadcastLiveEdgeCatchUpController.CatchUpDecision.Continue,
        BroadcastLiveEdgeCatchUpController.CatchUpDecision.NoChange,
        -> Unit
    }
}

@UnstableApi
private fun VideoPlayerManager.startBroadcastCatchUpMonitor(sessionPlayer: ExoPlayer) {
    activeBroadcastCatchUpJob?.cancel()
    activeBroadcastCatchUpJob = managerScope.launch {
        while (exoPlayer === sessionPlayer && activeBroadcastCatchUpController?.isCatchingUp == true) {
            delay(BroadcastLiveEdgeCatchUpController.POLL_INTERVAL_MS)
            evaluateBroadcastLiveEdgeCatchUp(sessionPlayer)
        }
    }
}

private fun VideoPlayerManager.stopBroadcastCatchUpMonitor() {
    activeBroadcastCatchUpJob?.cancel()
    activeBroadcastCatchUpJob = null
}

private const val DEFAULT_LIVE_TARGET_OFFSET_MS = 10_000L
private const val DEFAULT_LIVE_MIN_OFFSET_MS = 4_000L
private const val DEFAULT_LIVE_MAX_OFFSET_MS = 20_000L
private const val BROADCAST_RTSP_TIMEOUT_MS = 3_000L
private const val HTTP_NOT_FOUND = 404
private const val HTTP_GONE = 410
private const val STREAM_FRAME_CAPTURE_DELAY_MS = 750L
private const val STREAM_FRAME_CAPTURE_WIDTH = 640
private const val STREAM_FRAME_CAPTURE_HEIGHT = 360
