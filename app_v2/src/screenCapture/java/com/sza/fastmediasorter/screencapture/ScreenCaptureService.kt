package com.sza.fastmediasorter.screencapture

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.clipboard.ImageClipboardWriter
import com.sza.fastmediasorter.core.notification.NotificationIcons
import com.sza.fastmediasorter.core.notification.NotificationIds
import com.sza.fastmediasorter.core.screencapture.RemoteScreenshotResult
import com.sza.fastmediasorter.core.screencapture.ScreenshotGestureActionDispatcher
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.SaveFallbackReason
import com.sza.fastmediasorter.domain.model.ScreenshotGestureAction
import com.sza.fastmediasorter.domain.model.ScreenshotGestureDirection
import com.sza.fastmediasorter.domain.model.ScreenshotGestureZone
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.SaveScreenshotUseCase
import com.sza.fastmediasorter.util.ScreenshotDestinationPolicy
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class ScreenCaptureService : Service() {

    @Inject
    lateinit var settingsRepository: Lazy<SettingsRepository>

    @Inject
    lateinit var resourceRepository: Lazy<ResourceRepository>

    @Inject
    lateinit var saveScreenshotUseCase: Lazy<SaveScreenshotUseCase>

    @Inject
    lateinit var actionDispatcher: Lazy<ScreenshotGestureActionDispatcher>

    @Inject
    lateinit var imageClipboardWriter: Lazy<ImageClipboardWriter>

    @Inject
    lateinit var networkStateMonitor: Lazy<com.sza.fastmediasorter.core.network.NetworkStateMonitor>

    @Inject
    lateinit var saveFallbackNotifier: Lazy<com.sza.fastmediasorter.core.save.SaveFallbackNotifier>

    @Inject
    lateinit var remotePerformer: Lazy<RemoteScreenshotPerformerImpl>

    private var gestureDirection: String? = null
    private var gestureZone: String? = null
    private var requestedAction: String? = null
    private var remoteCapture = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureFinished = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (captureFinished) return
            Timber.w("ScreenCaptureService: MediaProjection stopped before save finished")
            finishWithError()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (mediaProjection != null || captureFinished) {
            return START_NOT_STICKY
        }

        startForegroundCompat()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        gestureDirection = intent?.getStringExtra(EXTRA_GESTURE_DIRECTION)
        gestureZone = intent?.getStringExtra(EXTRA_GESTURE_ZONE)
        requestedAction = intent?.getStringExtra(EXTRA_ACTION)
        remoteCapture = intent?.getBooleanExtra(EXTRA_REMOTE_CAPTURE, false) ?: false
        val resultData = intent?.readResultData()
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Timber.w("ScreenCaptureService: missing MediaProjection consent extras")
            finishWithError()
            return START_NOT_STICKY
        }

        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        if (projectionManager == null) {
            Timber.w("ScreenCaptureService: MediaProjectionManager unavailable")
            finishWithError()
            return START_NOT_STICKY
        }

        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            Timber.w("ScreenCaptureService: getMediaProjection returned null")
            finishWithError()
            return START_NOT_STICKY
        }

        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        val spec = captureSpec()
        val reader = ImageReader.newInstance(spec.width, spec.height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ onImageAvailable() }, mainHandler)

        virtualDisplay = projection.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            spec.width,
            spec.height,
            spec.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseCaptureResources()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun onImageAvailable() {
        if (captureFinished) return
        val image = imageReader?.acquireLatestImage() ?: return
        captureFinished = true
        serviceScope.launch {
            processCapture(image)
        }
    }

    private suspend fun processCapture(image: Image) {
        try {
            val bitmap = withContext(Dispatchers.Default) { imageToBitmap(image) }

            // Remote single-frame mode (REMOTE-CONTROL rule 26): save via the shared screenshot
            // destination policy and SaveScreenshotUseCase; clipboard copy and post-capture
            // gesture actions belong to the person-initiated path only.
            if (remoteCapture) {
                processRemoteCapture(bitmap)
                return
            }

            val settings = settingsRepository.get().getSettings().first()

            // Copy to clipboard from the live bitmap before the save use case recycles it;
            // independent of the post-capture action and the save destination.
            if (settings.copyScreenshotToClipboard && imageClipboardWriter.get().copyBitmap(bitmap)) {
                toast(getString(R.string.screen_capture_copied_to_clipboard))
            }

            val action = resolveGestureAction()

            // S1042: OCR actions skip the gallery save - stage the raw frame to a private temp file and
            // open the unified crop/OCR/translate screen, which saves only the cropped result. No
            // "saved to gallery" toast, since the raw screenshot is not persisted to the gallery.
            if (action == ScreenshotGestureAction.OCR_TRANSLATE) {
                val tempFile = withContext(Dispatchers.IO) {
                    actionDispatcher.get().stageOcrSourceFile(applicationContext, bitmap)
                }
                if (tempFile != null) {
                    actionDispatcher.get().launchOcrCropFlow(applicationContext, tempFile)
                    finishSuccessfully()
                } else {
                    Timber.e("ScreenCaptureService: failed to stage OCR source frame")
                    finishWithError()
                }
                return
            }

            val destination = resolveScreenshotDestination(settings)
            when (val result = saveScreenshotUseCase.get().invoke(bitmap, destination.target)) {
                is SaveScreenshotUseCase.SaveResult.Success -> {
                    toast(getString(R.string.screen_capture_saved_to, result.destinationLabel, result.fileName))
                    notifyFallbackIfNeeded(
                        result.fallbackReason,
                        result.destinationLabel,
                        destination.selectedResourceName
                    )
                    actionDispatcher.get().runPostSave(applicationContext, action, result.savedUri)
                    finishSuccessfully()
                }
                is SaveScreenshotUseCase.SaveResult.Failure -> {
                    Timber.e(result.error, "ScreenCaptureService: screenshot save failed")
                    finishWithError()
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "ScreenCaptureService: capture processing failed")
            finishWithError()
        } finally {
            image.close()
        }
    }

    /**
     * Remote single-frame completion (REMOTE-CONTROL rule 26): save via the shared screenshot
     * destination policy and [SaveScreenshotUseCase] so the PNG lands in the selected screenshot
     * folder or public MediaStore screenshot folder with a CAPTURE-OUTPUT tIME chunk, publish its
     * path to the performer, and stop the projection either way (no capture outlives its answer).
     */
    private suspend fun processRemoteCapture(bitmap: Bitmap) {
        try {
            val settings = settingsRepository.get().getSettings().first()
            val destination = resolveScreenshotDestination(settings)
            when (val result = saveScreenshotUseCase.get().invoke(bitmap, destination.target)) {
                is SaveScreenshotUseCase.SaveResult.Success -> {
                    toast(getString(R.string.screen_capture_saved_to, result.destinationLabel, result.fileName))
                    notifyFallbackIfNeeded(
                        result.fallbackReason,
                        result.destinationLabel,
                        destination.selectedResourceName
                    )
                    remotePerformer.get().publish(RemoteScreenshotResult.Saved(result.savedPath))
                    finishSuccessfully()
                }
                is SaveScreenshotUseCase.SaveResult.Failure -> {
                    Timber.e(result.error, "ScreenCaptureService: remote screenshot save failed")
                    finishWithError()
                }
            }
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private suspend fun resolveScreenshotDestination(settings: AppSettings): ResolvedDestination {
        val resources = resourceRepository.get().getAllResourcesSync()
        val target = ScreenshotDestinationPolicy().resolve(
            selectedResourceId = settings.screenshotDestinationResourceId,
            resources = resources,
            isResourceReachable = { networkStateMonitor.get().canReach(it.type) }
        )
        val selectedResourceName = resources
            .firstOrNull { it.id.toString() == settings.screenshotDestinationResourceId }
            ?.name.orEmpty()
        return ResolvedDestination(target = target, selectedResourceName = selectedResourceName)
    }

    private fun notifyFallbackIfNeeded(
        fallbackReason: SaveFallbackReason?,
        folderLabel: String,
        selectedResourceName: String
    ) {
        fallbackReason?.let { reason ->
            saveFallbackNotifier.get().notify(
                reason = reason,
                folderLabel = folderLabel,
                resourceName = selectedResourceName,
                background = true
            )
        }
    }

    /** Resolves the configured gesture action for the fired zone+direction; absent -> silent save. */
    private suspend fun resolveGestureAction(): ScreenshotGestureAction {
        requestedAction?.let { actionName ->
            ScreenshotGestureAction.entries.firstOrNull { it.name == actionName }?.let { return it }
        }
        // Direction was gated to non-DO_NOT_USE in the overlay host; absent/unknown -> silent save.
        val direction = gestureDirection?.let {
            runCatching { ScreenshotGestureDirection.valueOf(it) }.getOrNull()
        }
        // S0847: zone identifies which of the four edge bands fired; absent -> LEFT_TOP (legacy single strip).
        val zone = gestureZone?.let {
            runCatching { ScreenshotGestureZone.valueOf(it) }.getOrNull()
        } ?: ScreenshotGestureZone.LEFT_TOP
        return if (direction != null) {
            actionDispatcher.get().actionFor(zone, direction)
        } else {
            ScreenshotGestureAction.SILENT_SCREENSHOT
        }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes.first()
        val width = image.width
        val height = image.height
        val rowPadding = plane.rowStride - plane.pixelStride * width
        val bitmap = Bitmap.createBitmap(
            width + rowPadding / plane.pixelStride,
            height,
            Bitmap.Config.ARGB_8888
        )
        bitmap.copyPixelsFromBuffer(plane.buffer)
        val cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height)
        if (cropped != bitmap) {
            bitmap.recycle()
        }
        return cropped
    }

    private fun captureSpec(): CaptureSpec {
        val metrics = resources.displayMetrics
        val windowManager = getSystemService(WindowManager::class.java)
        val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager?.maximumWindowMetrics?.bounds
        } else {
            null
        }
        val width = bounds?.width() ?: metrics.widthPixels
        val height = bounds?.height() ?: metrics.heightPixels
        return CaptureSpec(width = width, height = height, densityDpi = metrics.densityDpi)
    }

    private fun finishSuccessfully() {
        releaseCaptureResources()
        stopForegroundCompat()
        stopSelf()
    }

    private fun finishWithError() {
        // Every failure path of a remote request answers it at once - a missing consent extra, a
        // stopped projection, a failed write - instead of leaving the verb to its wait's ceiling.
        if (remoteCapture) {
            remotePerformer.get().publish(RemoteScreenshotResult.Failed(REMOTE_FAILED_MESSAGE))
        }
        releaseCaptureResources()
        toast(getString(R.string.save_frame_error), Toast.LENGTH_LONG)
        stopForegroundCompat()
        stopSelf()
    }

    private fun releaseCaptureResources() {
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

        virtualDisplay?.release()
        virtualDisplay = null

        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null
    }

    private fun startForegroundCompat() {
        createChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(getString(R.string.screen_capture_service_notification_title))
            .setContentText(getString(R.string.screen_capture_service_notification_text))
            .setOngoing(true)
            .setSilent(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.screen_capture_service_notification_title),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun toast(message: String, duration: Int = Toast.LENGTH_SHORT) {
        Toast.makeText(this, message, duration).show()
    }

    private fun Intent.readResultData(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(EXTRA_RESULT_DATA)
        }

    private data class ResolvedDestination(
        val target: ScreenshotDestinationPolicy.Target,
        val selectedResourceName: String
    )

    private data class CaptureSpec(
        val width: Int,
        val height: Int,
        val densityDpi: Int
    )

    companion object {
        const val EXTRA_RESULT_CODE = "screen_capture_result_code"
        const val EXTRA_RESULT_DATA = "screen_capture_result_data"
        const val EXTRA_GESTURE_DIRECTION = "gesture_direction"
        const val EXTRA_GESTURE_ZONE = "gesture_zone"
        const val EXTRA_ACTION = "screen_capture_action"
        const val EXTRA_REMOTE_CAPTURE = "screen_capture_remote"

        private const val CHANNEL_ID = "screen_capture_service"
        private const val NOTIFICATION_ID = NotificationIds.SCREEN_CAPTURE
        private const val VIRTUAL_DISPLAY_NAME = "screen_capture_service"
        private const val REMOTE_FAILED_MESSAGE = "The screenshot was not saved."

        fun start(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            direction: String? = null,
            zone: String? = null,
            action: String? = null,
            remoteCapture: Boolean = false,
        ) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                direction?.let { putExtra(EXTRA_GESTURE_DIRECTION, it) }
                zone?.let { putExtra(EXTRA_GESTURE_ZONE, it) }
                action?.let { putExtra(EXTRA_ACTION, it) }
                if (remoteCapture) putExtra(EXTRA_REMOTE_CAPTURE, true)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
