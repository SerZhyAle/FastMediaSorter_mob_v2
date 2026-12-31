package com.sza.fastmediasorter.broadcast

import android.Manifest
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.audio.CustomAudioEffect
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.encoder.input.video.CameraOpenException
import com.pedro.library.view.GlStreamInterface
import com.pedro.rtspserver.RtspServerCamera2
import com.pedro.rtspserver.server.ClientListener
import com.pedro.rtspserver.server.IpType
import com.pedro.rtspserver.server.ServerClient
import com.pedro.rtspserver.util.RtspServerStreamClient
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CameraDevicePresence
import com.sza.fastmediasorter.core.network.LanAddressResolver
import com.sza.fastmediasorter.core.notification.NotificationIds
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorDto
import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointDto
import com.sza.fastmediasorter.data.broadcast.auth.BroadcastCredentialRegistry
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeVideoRelayFeed
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

@Suppress("MagicNumber", "TooManyFunctions")
@AndroidEntryPoint
class VideoBroadcastService : Service(), ConnectChecker, ClientListener {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var announceBroadcastEnd: AnnounceBroadcastEndUseCase

    @Inject
    lateinit var credentialRegistry: BroadcastCredentialRegistry

    @Volatile
    private var rtspGate: RtspGatedPort? = null

    @Inject
    lateinit var previewProvider: BroadcastPreviewProvider

    @Inject
    lateinit var relayFeed: ExchangeVideoRelayFeed

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cameraServer: RtspServerCamera2? = null

    @Volatile
    private var relayTap: RelayTapRecordController? = null

    private val isStreaming = AtomicBoolean(false)

    // Written by onStartCommand on the main thread, read and written by openSession() on the IO scope.
    @Volatile
    private var currentMode: BroadcastMode = BroadcastMode.VIDEO_AUDIO

    @Volatile
    private var currentMicEnabled = true

    @Volatile
    private var pendingLensId: String? = null

    @Volatile
    private var activePhysicalId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("ReturnCount")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBroadcast()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MIC -> {
                toggleMicInternal()
                return START_STICKY
            }
            ACTION_SELECT_LENS -> {
                intent.getStringExtra(EXTRA_LENS_ID)?.let(::selectLensInternal)
                return START_STICKY
            }
            ACTION_TOGGLE_CAMERA -> {
                toggleCameraInternal()
                return START_STICKY
            }
            ACTION_TOGGLE_TORCH -> {
                toggleTorchInternal()
                return START_STICKY
            }
            ACTION_SWITCH_MODE -> {
                switchModeInternal(intent)
                return START_STICKY
            }
        }

        val modeName = intent?.getStringExtra(EXTRA_MODE)
        currentMode = modeName?.let { runCatching { BroadcastMode.valueOf(it) }.getOrNull() }
            ?: BroadcastMode.VIDEO_AUDIO
        pendingLensId = intent?.getStringExtra(EXTRA_LENS_ID)

        val missingCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        // VIDEO_ONLY never opens the microphone, and the entry screen does not ask for it in that mode.
        val missingAudio = currentMode != BroadcastMode.VIDEO_ONLY &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED

        // Reachable only if a grant was revoked between the companion's check and this callback: a typed
        // foreground start without its permission is refused by Android 14, so this branch cannot keep
        // the startForegroundService() promise and the promise is refused before it is made (S3267).
        if (missingCamera || missingAudio) {
            Timber.w(
                "VideoBroadcastService: permissions missing (camera: %b, audio: %b)",
                missingCamera,
                missingAudio,
            )
            _state.value = BroadcastState.Failed(
                BroadcastFailure.MICROPHONE_PERMISSION,
                "Camera or Microphone permission missing"
            )
            stopSelf()
            return START_NOT_STICKY
        }

        // Before the reentrancy guard and before the asynchronous session work (S3267).
        if (!enterForeground()) {
            _state.value = BroadcastState.Failed(
                BroadcastFailure.MICROPHONE_PERMISSION,
                "Microphone permission missing for a video-only session"
            )
            stopSelf()
            return START_NOT_STICKY
        }

        startBroadcast()
        return START_STICKY
    }

    /**
     * False only when the platform offers this session no legal foreground type at all - the caller
     * then has nothing to keep and stops, which is the one shape that can still cost the process.
     * Step 01.2's guard keeps that case out of reach by refusing the start before it is made.
     */
    private fun enterForeground(): Boolean {
        // The stop action must reach this service: the shared factory defaults to the audio service,
        // which left a video session with no way to stop outside the control screen (S3058 run 1).
        val notification = BroadcastNotificationFactory.createNotification(
            context = this,
            stopIntent = stopIntent(this),
            titleRes = R.string.broadcast_notification_video_title,
            textRes = R.string.broadcast_notification_video_text,
        )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NotificationIds.PHONE_BROADCAST, notification)
            return true
        }
        val declared = declaredForegroundServiceTypes(this)
        val type = resolveForegroundType(declared)
            ?: (declared and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        val entered = type != 0
        if (entered) {
            startForeground(NotificationIds.PHONE_BROADCAST, notification, type)
        } else {
            Timber.w("VideoBroadcastService: no foreground type available for this session")
        }
        return entered
    }

    private fun leaveForegroundAndStop() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startBroadcast() {
        if (!isStreaming.compareAndSet(false, true)) return

        serviceScope.launch { openSession() }
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private suspend fun openSession() {
        val config = readSessionConfig()
        // The settings read suspends, and a stop landing during it must not be followed by a camera open.
        if (!isStreaming.get()) return
        val port = config.rtspPort
        val lanHost = resolveLanHostOrFail() ?: return
        // Checked before the camera library is built: a device with no camera would otherwise reach the
        // generic catch below and be reported as a network failure.
        if (currentMode != BroadcastMode.AUDIO_ONLY && !CameraDevicePresence.hasCameraDevice(this)) {
            failCameraUnavailable("No camera on this device")
            return
        }

        try {
            // Always headless: the control screen attaches its preview later through BroadcastPreviewProvider,
            // once its surface exists.
            val gated = RtspGatedPort(port, credentialRegistry)
            rtspGate?.close()
            rtspGate = gated
            val camera = RtspServerCamera2(this, this, gated.innerPort)
            if (!prepareEncoders(camera, config)) return

            val streamClient = configureStreamClient(camera)
            gated.closeLibrary(streamClient)
            gated.open()
            val lensId = startStreamOnLens(camera)
            // Published before the recheck: a stop landing after startStreamOnLens() finds the camera in
            // the field, and one landing before it is caught here, so the camera cannot outlive the session.
            if (!isStreaming.get()) {
                discardStoppedCamera(camera)
                return
            }

            val endpoint = publishableEndpoint(streamClient.getEndPointConnection(), lanHost)
            val endpointDto = BroadcastEndpointDto(
                url = endpoint,
                transport = "RTSP",
                mode = currentMode.name,
                videoCodec = "h264",
                audioCodec = if (currentMode != BroadcastMode.VIDEO_ONLY) "aac" else null,
                sampleRate = if (currentMode != BroadcastMode.VIDEO_ONLY) config.sampleRateHz else null,
                bitrate = config.videoBitrateBps,
                isLive = true,
                targetLatencyMs = 200L
            )
            val dto = BroadcastDescriptorDto(
                schemaVersion = 1,
                url = endpoint,
                title = config.streamTitle,
                mode = currentMode.name,
                sourceId = config.sourceDeviceId,
                endpoints = listOf(endpointDto),
                isLive = true,
                targetLatencyMs = 200L
            )

            currentMicEnabled = currentMode != BroadcastMode.VIDEO_ONLY
            val liveLensId = lensId ?: camera.currentCameraId
            _state.value = BroadcastState.Live(
                descriptor = dto,
                startedAtElapsedRealtimeMs = SystemClock.elapsedRealtime(),
                cameraEnabled = true,
                microphoneEnabled = currentMicEnabled,
                activeLensId = liveLensId,
                torchAvailable = lensHasFlash(liveLensId),
            )
            Timber.d("VideoBroadcastService: RTSP streaming started at %s", endpoint)
        } catch (e: CameraOpenException) {
            Timber.w(e, "VideoBroadcastService: camera did not open for the RTSP session")
            failCameraUnavailable(e.message ?: "Camera did not open")
        } catch (e: Exception) {
            Timber.e(e, "VideoBroadcastService: failed to start RTSP server")
            _state.value = BroadcastState.Failed(
                BroadcastFailure.NETWORK_UNAVAILABLE,
                e.message ?: "Failed to start RTSP server"
            )
            isStreaming.set(false)
            leaveForegroundAndStop()
        }
    }

    private fun failCameraUnavailable(detail: String) {
        _state.value = BroadcastState.Failed(BroadcastFailure.CAMERA_UNAVAILABLE, detail)
        isStreaming.set(false)
        leaveForegroundAndStop()
    }

    /** False after it has already failed the session: the caller only has to return. */
    private fun prepareEncoders(camera: RtspServerCamera2, config: BroadcastSessionConfig): Boolean {
        // RootEncoder rotates both the pixels and encoder dimensions for the display orientation at the start;
        // the dimensions stay for the session, the pixels follow later turns (followScreenRotation).
        val rotation = CameraHelper.getCameraOrientation(this)
        val videoPrepared = camera.prepareVideo(
            config.videoWidth,
            config.videoHeight,
            config.videoFps,
            config.videoBitrateBps,
            rotation
        )
        val audioPrepared: Boolean = if (currentMode != BroadcastMode.VIDEO_ONLY) {
            camera.prepareAudio(config.bitRateBps, config.sampleRateHz, config.channelCount >= 2)
        } else {
            true
        }

        attachAudioEffect(camera, config)

        if (!videoPrepared || !audioPrepared) {
            Timber.w(
                "VideoBroadcastService: RtspServerCamera2 prepare failed (video: %b, audio: %b)",
                videoPrepared,
                audioPrepared
            )
            _state.value = BroadcastState.Failed(
                BroadcastFailure.ENCODER_UNAVAILABLE,
                "RtspServerCamera2 prepare failed"
            )
            isStreaming.set(false)
            leaveForegroundAndStop()
            return false
        }
        followScreenRotation(camera)
        return true
    }

    /**
     * S4418: the picture turns with the screen, the way the player's video does, instead of keeping the
     * orientation the session started in. The encoder frame cannot change size mid-stream, so after a turn
     * listeners get the picture upright inside the frame it was prepared with. The library turns it only
     * once the screen itself has turned, so a screen locked by the rotation settings keeps it still.
     */
    private fun followScreenRotation(camera: RtspServerCamera2) {
        val renderer = camera.glInterface as? GlStreamInterface ?: return
        renderer.autoHandleOrientation = true
    }

    /**
     * LIVE-BROADCAST producer rule 1: with no LAN address the session never starts, so neither the camera
     * nor the microphone opens for a descriptor nobody could reach.
     */
    private fun resolveLanHostOrFail(): String? {
        val lanHost = LanAddressResolver(this).resolve()
        if (lanHost == null) {
            Timber.w("VideoBroadcastService: no LAN address, session not started")
            _state.value = BroadcastState.Failed(BroadcastFailure.NETWORK_UNAVAILABLE, "No LAN address")
            isStreaming.set(false)
            leaveForegroundAndStop()
        }
        return lanHost
    }

    private fun publishableEndpoint(libraryEndpoint: String, lanHost: String): String =
        checkNotNull(RtspEndpointAddress.onLanHost(libraryEndpoint, lanHost, rtspGate?.publicPort)) {
            "RTSP endpoint $libraryEndpoint cannot be published on $lanHost"
        }

    private fun configureStreamClient(camera: RtspServerCamera2): RtspServerStreamClient {
        val streamClient = camera.streamClient
        // The server announces an audio track in the SDP unless told otherwise, and Camera only prepares none.
        streamClient.setOnlyVideo(currentMode == BroadcastMode.VIDEO_ONLY)
        // Left on All, the library publishes the first address it meets - an IPv6 one on the test device -
        // while the audio link of the same phone is IPv4, so one phone handed out two address families.
        streamClient.forceIpType(IpType.IPv4)
        // ConnectChecker's success and disconnect callbacks do not fire per RTSP client; the counter stayed at
        // zero with a listener receiving bytes (device run 2026-09-13).
        streamClient.setClientListener(this)
        return streamClient
    }

    /** Starts the stream on the lens the user picked and returns that lens id, or null for the default camera. */
    private fun startStreamOnLens(camera: RtspServerCamera2): String? {
        val lensId = pendingLensId
        if (lensId != null) {
            // Headless and not yet streaming, startPreview only records which camera startStream opens.
            camera.startPreview(BroadcastLensOption.logicalIdOf(lensId))
        }
        // Set before the encoders start, so the tap sees the format that carries the SPS and PPS.
        val tap = RelayTapRecordController(
            relayFeed,
            hasAudio = currentMode != BroadcastMode.VIDEO_ONLY,
        ) { cameraServer?.requestKeyFrame() }
        camera.setRecordController(tap)
        relayTap = tap
        camera.startStream()
        cameraServer = camera
        previewProvider.attachCamera(camera)
        lensId?.let { BroadcastLensOption.physicalIdOf(it) }?.let { openPhysicalLens(camera, it) }
        return lensId
    }

    private suspend fun readSessionConfig(): BroadcastSessionConfig {
        val settings = settingsRepository.getSettings().first()
        val broadcast = settings.broadcast
        val sourceDeviceId = broadcast.sourceDeviceId ?: run {
            // Re-checked under the transform lock: a concurrent session may have minted the id first.
            var id = UUID.randomUUID().toString()
            settingsRepository.updateSettings { current ->
                val existing = current.broadcast.sourceDeviceId
                if (existing != null) {
                    id = existing
                    current
                } else {
                    current.copy(broadcast = current.broadcast.copy(sourceDeviceId = id))
                }
            }
            id
        }
        return BroadcastSessionConfig(
            streamTitle = broadcast.streamTitle.ifBlank { BroadcastSessionConfig.DEFAULT.streamTitle },
            bitRateBps = broadcast.bitRateBps,
            port = broadcast.port,
            sampleRateHz = broadcast.sampleRateHz,
            channelCount = broadcast.channelCount,
            sourceDeviceId = sourceDeviceId,
            micGainPercent = broadcast.micGainPercent,
            videoWidth = broadcast.videoWidth,
            videoHeight = broadcast.videoHeight,
            videoFps = broadcast.videoFps,
            videoBitrateBps = broadcast.videoBitrateBps,
        )
    }

    private fun toggleMicInternal() {
        val camera = cameraServer ?: return
        if (camera.isAudioMuted) {
            camera.enableAudio()
            currentMicEnabled = true
        } else {
            camera.disableAudio()
            currentMicEnabled = false
        }
        val currentLive = _state.value as? BroadcastState.Live
        if (currentLive != null) {
            _state.value = currentLive.copy(microphoneEnabled = currentMicEnabled)
        }
    }

    /**
     * Camera2 opens a logical camera and narrows it to a physical sub-lens afterwards, and the library
     * keeps the physical id across re-opens, so a sub-lens is cleared before another logical camera opens -
     * the old physical id is not a lens of the new camera.
     */
    private fun selectLensInternal(lensId: String) {
        val camera = cameraServer ?: return
        val liveState = _state.value as? BroadcastState.Live ?: return
        val logicalId = BroadcastLensOption.logicalIdOf(lensId)
        try {
            // activePhysicalId is only ever set on API 28+ (openPhysicalLens), so the check is the same invariant.
            if (activePhysicalId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                camera.openPhysicalCamera(null)
                activePhysicalId = null
            }
            if (logicalId != camera.currentCameraId) {
                camera.switchCamera(logicalId)
            }
            BroadcastLensOption.physicalIdOf(lensId)?.let { openPhysicalLens(camera, it) }
            // S4281: a re-open ends with the lamp out and the state saying so, whatever flag the library kept.
            douseTorch(camera)
            val hasFlash = lensHasFlash(lensId)
            _state.value = liveState.copy(
                activeLensId = lensId,
                torchAvailable = hasFlash,
                torchEnabled = false,
            )
        } catch (e: CameraOpenException) {
            Timber.w(
                e,
                "VideoBroadcastService: lens %s did not open, the previous lens stays on air",
                lensId,
            )
        }
    }

    /** A sub-lens that refuses to open leaves its logical camera on air rather than ending the session. */
    private fun openPhysicalLens(camera: RtspServerCamera2, physicalId: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            camera.openPhysicalCamera(physicalId)
            activePhysicalId = physicalId
        } catch (e: CameraOpenException) {
            Timber.w(e, "VideoBroadcastService: physical lens %s did not open", physicalId)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "VideoBroadcastService: physical lens %s is unknown to Camera2", physicalId)
        }
    }

    /**
     * Camera off is a video mute: the RTSP session, its URL and its listeners stay, and the stream
     * carries black frames. Stopping the stream dropped every listener and invalidated the link that
     * had been handed out (S3058 run 1, S3050).
     */
    private fun toggleCameraInternal() {
        val liveState = _state.value as? BroadcastState.Live ?: return
        val cameraOn = !liveState.cameraEnabled
        previewProvider.setVideoMuted(!cameraOn)
        // S4281: a lamp lit behind black frames lights nothing for the viewers and only drains the battery.
        if (!cameraOn) cameraServer?.let(::douseTorch)
        _state.value = liveState.copy(
            cameraEnabled = cameraOn,
            torchEnabled = liveState.torchEnabled && cameraOn,
        )
    }

    /**
     * S4281: the flash of the lens on air. Availability comes from the camera characteristics of the logical
     * camera, not from the library: the library knows its lens only once the camera has opened, and the control
     * screen needs the answer the moment the session goes live.
     */
    private fun lensHasFlash(lensId: String?): Boolean {
        if (lensId == null) return false
        return try {
            val manager = getSystemService(CameraManager::class.java)
            manager.getCameraCharacteristics(BroadcastLensOption.logicalIdOf(lensId))
                .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } catch (e: CameraAccessException) {
            Timber.w(e, "VideoBroadcastService: flash of lens %s is unknown", lensId)
            false
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "VideoBroadcastService: lens %s is unknown to Camera2", lensId)
            false
        }
    }

    /** Lights or puts out the flash; the published state is read back from the library, not assumed. */
    @Suppress("TooGenericExceptionCaught")
    private fun toggleTorchInternal() {
        val camera = cameraServer
        val liveState = (_state.value as? BroadcastState.Live)?.takeIf { it.cameraEnabled && it.torchAvailable }
        if (camera == null || liveState == null) return
        try {
            if (camera.isLanternEnabled) camera.disableLantern() else camera.enableLantern()
        } catch (e: Exception) {
            Timber.w(e, "VideoBroadcastService: torch toggle failed, the lamp stays as it was")
        }
        _state.value = liveState.copy(torchEnabled = camera.isLanternEnabled)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun douseTorch(camera: RtspServerCamera2) {
        try {
            if (camera.isLanternEnabled) camera.disableLantern()
        } catch (e: Exception) {
            Timber.w(e, "VideoBroadcastService: torch did not go out")
        }
    }

    /**
     * Re-opens the session in the other video mode while the service stays foreground. The previous
     * `Live` stays published until the new one replaces it, so the control screen never falls back to
     * its idle layout and its pre-start preview never grabs the camera the session is re-opening.
     * A null [cameraServer] means a session is still opening, and a second re-open would race it.
     */
    private fun switchModeInternal(intent: Intent) {
        val mode = BroadcastMode.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_MODE) }
        val switchable = mode != null && mode != BroadcastMode.AUDIO_ONLY && mode != currentMode &&
            _state.value is BroadcastState.Live && cameraServer != null
        if (!switchable) return
        releaseCamera()
        // S4281: the previous Live stays published through the re-open, so its torch flags are cleared here.
        (_state.value as? BroadcastState.Live)?.let {
            _state.value = it.copy(torchAvailable = false, torchEnabled = false)
        }
        _listenerCount.value = 0
        currentMode = checkNotNull(mode)
        pendingLensId = intent.getStringExtra(EXTRA_LENS_ID)
        // The foreground types follow the mode: VIDEO_AUDIO needs the microphone type VIDEO_ONLY may lack.
        if (!enterForeground()) {
            _state.value = BroadcastState.Failed(
                BroadcastFailure.MICROPHONE_PERMISSION,
                "Microphone permission missing for the new broadcast mode"
            )
            leaveForegroundAndStop()
            return
        }
        startBroadcast()
    }

    private fun releaseCamera() {
        isStreaming.set(false)
        previewProvider.detachCamera()
        val camera = cameraServer
        if (camera != null) {
            douseTorch(camera)
            if (camera.isStreaming) {
                camera.stopStream()
            }
            if (camera.isOnPreview) {
                camera.stopPreview()
            }
        }
        cameraServer = null
        activePhysicalId = null
        relayTap?.release()
        relayTap = null
    }

    /** A camera the stop path already took is left alone: the field may by now hold a newer session's camera. */
    private fun discardStoppedCamera(camera: RtspServerCamera2) {
        if (cameraServer === camera) releaseCamera()
    }

    private fun stopBroadcast() {
        // A live session ends in contract order (LIVE-BROADCAST item T, DEVICE-EXCHANGE item DX): the exchange server
        // and the relay hear it first, then the viewers get the end signal of the stream, then the source stops.
        val live = _state.value is BroadcastState.Live
        if (live) {
            announceBroadcastEnd()
            rtspGate?.end()
        }
        releaseCamera()
        if (!live) rtspGate?.close()
        rtspGate = null
        _state.value = BroadcastState.Idle
        _listenerCount.value = 0
    }

    override fun onDestroy() {
        stopBroadcast()
        serviceScope.cancel()
        super.onDestroy()
    }

    // ConnectChecker implementations
    override fun onConnectionStarted(url: String) {
        Timber.d("VideoBroadcastService: client connecting: %s", url)
    }

    override fun onConnectionSuccess() {
        Timber.d("VideoBroadcastService: connection success")
    }

    override fun onConnectionFailed(reason: String) {
        Timber.w("VideoBroadcastService: connection failed: %s", reason)
    }

    override fun onDisconnect() {
        Timber.d("VideoBroadcastService: disconnect")
    }

    // The server removes a client from its list before it reports the disconnect, so its own count is the
    // truth on both edges and a missed or doubled callback cannot drift the number.
    // The library calls this inside its PLAY handling, before the client may send. Without a fresh IDR the
    // listener sees nothing until the encoder's next scheduled keyframe (LIVE-BROADCAST consumer rule 1).
    override fun onClientConnected(client: ServerClient) {
        relayFeed.requestKeyframe()
        publishListenerCount()
    }

    override fun onClientDisconnected(client: ServerClient) {
        publishListenerCount()
    }

    override fun onClientNewBitrate(bitrate: Long, client: ServerClient) = Unit

    private fun publishListenerCount() {
        _listenerCount.value = cameraServer?.streamClient?.getNumClients() ?: 0
    }

    override fun onAuthError() {
        Timber.w("VideoBroadcastService: auth error")
    }

    override fun onAuthSuccess() {
        Timber.d("VideoBroadcastService: auth success")
    }

    /**
     * Picks the foreground types this session may claim from what the flavor manifest declares. A build
     * without the camera type still needs a declared type for a video-only session, and the microphone is
     * the only one it has - Android 14 refuses that type until the permission is granted, hence null.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun resolveForegroundType(declared: Int): Int? {
        var type = declared and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        val needsMicrophoneType = currentMode != BroadcastMode.VIDEO_ONLY || type == 0
        if (needsMicrophoneType && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (!micGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return type
    }

    private fun attachAudioEffect(camera: RtspServerCamera2, config: BroadcastSessionConfig) {
        val gainPercent = config.micGainPercent
        val gainMultiplier = gainPercent / 100.0f
        val applyGain = gainPercent != 100

        if (currentMode != BroadcastMode.VIDEO_ONLY && applyGain) {
            camera.setCustomAudioEffect(object : CustomAudioEffect() {
                override fun process(pcmBuffer: ByteArray): ByteArray {
                    applyPcmGain(pcmBuffer, pcmBuffer.size, gainMultiplier)
                    return pcmBuffer
                }
            })
        }
    }

    private fun applyPcmGain(buffer: ByteArray, length: Int, gainMultiplier: Float) {
        var i = 0
        while (i + 1 < length) {
            val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
            val shortSample = sample.toShort()
            val scaled = (shortSample * gainMultiplier).toInt().coerceIn(-32768, 32767)
            buffer[i] = (scaled and 0xFF).toByte()
            buffer[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    companion object {
        const val ACTION_STOP = "com.sza.fastmediasorter.broadcast.action.VIDEO_STOP"
        const val ACTION_TOGGLE_MIC = "com.sza.fastmediasorter.broadcast.action.TOGGLE_MIC"
        const val ACTION_SELECT_LENS = "com.sza.fastmediasorter.broadcast.action.SELECT_LENS"
        const val ACTION_TOGGLE_CAMERA = "com.sza.fastmediasorter.broadcast.action.TOGGLE_CAMERA"
        const val ACTION_TOGGLE_TORCH = "com.sza.fastmediasorter.broadcast.action.TOGGLE_TORCH"
        const val ACTION_SWITCH_MODE = "com.sza.fastmediasorter.broadcast.action.SWITCH_MODE"

        private const val EXTRA_MODE = "mode"
        private const val EXTRA_LENS_ID = "lens_id"

        private val _state = MutableStateFlow<BroadcastState>(BroadcastState.Idle)
        val state: StateFlow<BroadcastState> = _state.asStateFlow()

        private val _listenerCount = MutableStateFlow(0)
        val listenerCount: StateFlow<Int> = _listenerCount.asStateFlow()

        /**
         * A start the service cannot honour is refused here rather than inside it: a promise made by
         * startForegroundService() and not kept costs the whole process, while a refusal made before
         * it is only a message (S3267).
         */
        fun start(context: Context, mode: BroadcastMode, lensId: String?) {
            val missingCamera = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
            val missingAudio = mode != BroadcastMode.VIDEO_ONLY &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            if (missingCamera || missingAudio) {
                Timber.w(
                    "VideoBroadcastService: start refused (camera: %b, audio: %b)",
                    missingCamera,
                    missingAudio,
                )
                _state.value = BroadcastState.Failed(
                    BroadcastFailure.MICROPHONE_PERMISSION,
                    "Camera or Microphone permission missing"
                )
                return
            }
            val intent = Intent(context, VideoBroadcastService::class.java).apply {
                putExtra(EXTRA_MODE, mode.name)
                putExtra(EXTRA_LENS_ID, lensId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopIntent(context: Context): Intent =
            Intent(context, VideoBroadcastService::class.java).apply {
                action = ACTION_STOP
            }

        fun stop(context: Context) {
            context.startService(stopIntent(context))
        }

        fun toggleMicrophone(context: Context) {
            val intent = Intent(context, VideoBroadcastService::class.java).apply {
                action = ACTION_TOGGLE_MIC
            }
            context.startService(intent)
        }

        fun selectLens(context: Context, lensId: String) {
            val intent = Intent(context, VideoBroadcastService::class.java).apply {
                action = ACTION_SELECT_LENS
                putExtra(EXTRA_LENS_ID, lensId)
            }
            context.startService(intent)
        }

        /** Only between the two video modes of a live session; the service ignores anything else. */
        fun switchMode(context: Context, mode: BroadcastMode, lensId: String?) {
            val intent = Intent(context, VideoBroadcastService::class.java).apply {
                action = ACTION_SWITCH_MODE
                putExtra(EXTRA_MODE, mode.name)
                putExtra(EXTRA_LENS_ID, lensId)
            }
            context.startService(intent)
        }

        fun toggleCamera(context: Context) {
            val intent = Intent(context, VideoBroadcastService::class.java).apply {
                action = ACTION_TOGGLE_CAMERA
            }
            context.startService(intent)
        }

        fun toggleTorch(context: Context) {
            val intent = Intent(context, VideoBroadcastService::class.java).apply {
                action = ACTION_TOGGLE_TORCH
            }
            context.startService(intent)
        }

        fun clearFailure() {
            if (_state.value is BroadcastState.Failed) {
                _state.value = BroadcastState.Idle
            }
        }

        /** The service's `foregroundServiceType` as the merged manifest of this flavor declares it (S3154). */
        @RequiresApi(Build.VERSION_CODES.Q)
        fun declaredForegroundServiceTypes(context: Context): Int {
            val component = ComponentName(context, VideoBroadcastService::class.java)
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getServiceInfo(component, 0)
            }
            return info.foregroundServiceType
        }
    }
}
