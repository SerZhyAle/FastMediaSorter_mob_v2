package com.sza.fastmediasorter.ui.player

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.net.Uri
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleCoroutineScope
import com.bumptech.glide.Glide
import com.bumptech.glide.Priority
import com.bumptech.glide.RequestBuilder
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.signature.ObjectKey
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.logging.LoggingHelper
import com.sza.fastmediasorter.core.util.AnimationPolicy
import com.sza.fastmediasorter.core.util.HeifSupportUtils
import com.sza.fastmediasorter.core.util.LocalFileProbe
import com.sza.fastmediasorter.core.util.MemoryTier
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.glide.CloudThumbnailData
import com.sza.fastmediasorter.data.network.glide.NetworkFileData
import com.sza.fastmediasorter.data.repository.AudioMetadataCacheRepository
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.sza.fastmediasorter.di.memoryPressureDecodeFormatResolver
import com.sza.fastmediasorter.domain.model.LetterboxHaloSettings
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.SearchAudioCoverUseCase
import com.sza.fastmediasorter.ui.image.ImageDisplayUtils
import com.sza.fastmediasorter.ui.player.helpers.AnimatedImageController
import com.sza.fastmediasorter.ui.player.helpers.AudioEmptyStateController
import com.sza.fastmediasorter.ui.player.helpers.AudioInfoDisplayHelper
import com.sza.fastmediasorter.ui.player.helpers.LoadingSource
import com.sza.fastmediasorter.ui.player.helpers.PanelStereoSingleEyeNotifier
import com.sza.fastmediasorter.ui.player.helpers.PlayerBindingSafeViews
import com.sza.fastmediasorter.ui.player.helpers.PlayerLoadingIndicatorCoordinator
import com.sza.fastmediasorter.ui.player.helpers.WindowMetricsCompat
import com.sza.fastmediasorter.ui.player.render.StereoImageCropTransformation
import com.sza.fastmediasorter.utils.SafDocumentProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/** PlayerActivity image loading: display cloud/network/local via Glide, preload adjacent, audio info overlay, audio-format ExoPlayer updates. */
class ImageLoadingManager(
    private val binding: ActivityPlayerUnifiedBinding,
    private val settingsRepository: SettingsRepository,
    private val searchAudioCoverUseCase: SearchAudioCoverUseCase,
    private val audioMetadataCacheRepository: AudioMetadataCacheRepository,
    private val okHttpClient: okhttp3.OkHttpClient,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val loadingIndicatorCoordinator: PlayerLoadingIndicatorCoordinator,
    private val panelStereoSingleEyeNotifier: PanelStereoSingleEyeNotifier,
    private val callback: ImageLoadingCallback
) {
    private val safeViews = PlayerBindingSafeViews(binding)

    // Detect memory tier for optimization strategy
    private val memoryTier: MemoryTier = MemoryTier.detect(binding.root.context)

    init {
        Timber.i("ImageLoadingManager: Initialized with memoryTier=$memoryTier")
    }

    interface ImageLoadingCallback {
        fun isFinishing(): Boolean
        fun isDestroyed(): Boolean
        fun releasePlayer()
        fun showError(message: String, exception: Throwable? = null)
        fun onImageDecodeError(fileName: String, exception: Throwable?, technicalDetails: String? = null) {
            showError(getString(R.string.player_image_error_corrupt), exception)
        }
        fun showToast(message: String)
        fun getWindowManager(): android.view.WindowManager
        fun onAudioMetadataLoaded(metadata: com.sza.fastmediasorter.domain.model.AudioMetadata, originatingPath: String)
        fun updateSlideShow()
        fun getAdjacentFiles(): List<MediaFile>
        fun getCurrentFile(): MediaFile?
        fun getCurrentResource(): com.sza.fastmediasorter.domain.model.MediaResource?
        suspend fun getCredentialsIdForResource(resourceId: Long): String?

        /** S2151: true when the failure was recognised and already surfaced by its own cause. */
        fun onNetworkMediaLoadFailed(candidates: List<Throwable>): Boolean

        /** Called on an instant cache miss when the resource is already known to be unreachable. */
        fun onFolderKnownUnreachable(fileName: String) {}
        fun getExoPlayer(): androidx.media3.exoplayer.ExoPlayer?
        fun getString(resId: Int): String
        fun isShowingCommandPanel(): Boolean
        fun isSlideshowActive(): Boolean
        fun isImageCropEditMode(): Boolean
        fun setAnimatedBadgeVisible(visible: Boolean)
        fun onImageContentLoaded() {}

        /** S0107: Called when a static (non-GIF) image is fully loaded; null on load failure or video transition. */
        fun onStaticImageLoaded(bitmap: android.graphics.Bitmap?) {}
    }

    // S0995: cumulative visual frame rotation (0/90/180/270) for the currently displayed image.
    // Re-applied after every Glide load so the angle carries to the next file within the session.
    private var sessionRotationAngle: Int = 0

    // Context for scale type determination (set before loading image)
    private var currentCropSetting: Boolean = true
    private var currentIsFullscreenOrSlideshow: Boolean = false
    private var currentDeviceWidth: Int = 0
    private var currentDeviceHeight: Int = 0
    private var currentTargetView: android.widget.ImageView? = null
    private var currentIsAnimatedContent: Boolean = false

    /** True while image mode is active; false when video/audio took over via [clearForVideoTransition]. */
    private var isInImageDisplayMode: Boolean = false
    private val animatedImageController = AnimatedImageController()

    /** Called when the user performs a pinch-zoom gesture on the current image or GIF. Injected from outside after construction; wires to FilenameOverlayAutoHideManager. Load-time PhotoView scale events are filtered before invoking this callback. */
    var onZoomInteraction: (() -> Unit)? = null

    /** True once Glide has successfully delivered the current image to PhotoView. Reset on every new displayImage() call to suppress load-time scale events. */
    private var isPhotoViewImageLoaded = false

    // Set by retryFromNetwork() for a single explicit user retry on an unreachable folder.
    private var forceNetworkRetryPath: String? = null

    // Non-null while an unreachable-folder load is restricted to Glide's local cache.
    private var cacheOnlyUnreachablePath: String? = null

    private var dynamicBackgroundProcessor: DynamicBackgroundProcessor? = null
    private var isDynamicBackgroundEnabled: Boolean = false
    private var letterboxHaloSettings = LetterboxHaloSettings()
    private val decodeFormatResolver by lazy { binding.root.context.memoryPressureDecodeFormatResolver() }
    private var currentStereoMode: StereoMode = StereoMode.MONO

    // Default true; PlayerManagerInitializer overrides it on the first settings emission.
    private var panelStereoSingleEyeEnabled: Boolean = true

    private val imagePreloadHelper: ImagePreloadHelper by lazy {
        ImagePreloadHelper(
            binding = binding,
            lifecycleScope = lifecycleScope,
            memoryTier = memoryTier,
            callback = object : ImagePreloadHelper.Callback {
                override fun getAdjacentFiles() = callback.getAdjacentFiles()
                override fun getCurrentResource() = callback.getCurrentResource()
            }
        )
    }

    private val audioInfoHelper: AudioInfoDisplayHelper by lazy {
        AudioInfoDisplayHelper(
            binding = binding,
            lifecycleScope = lifecycleScope,
            callback = object : AudioInfoDisplayHelper.Callback {
                override fun getString(resId: Int) = callback.getString(resId)
                override fun getExoPlayer() = callback.getExoPlayer()
            }
        )
    }

    private val audioCoverArtLoader: AudioCoverArtLoader by lazy {
        AudioCoverArtLoader(
            binding = binding,
            lifecycleScope = lifecycleScope,
            settingsRepository = settingsRepository,
            searchAudioCoverUseCase = searchAudioCoverUseCase,
            audioMetadataCacheRepository = audioMetadataCacheRepository,
            okHttpClient = okHttpClient,
            memoryTier = memoryTier,
            currentFilePathProvider = { callback.getCurrentFile()?.path },
            callback = object : AudioCoverArtLoader.Callback {
                override fun onAudioMetadataLoaded(
                    metadata: com.sza.fastmediasorter.domain.model.AudioMetadata,
                    originatingPath: String
                ) = callback.onAudioMetadataLoaded(metadata, originatingPath)
            }
        )
    }

    fun setAudioEmptyStateController(controller: AudioEmptyStateController) {
        audioCoverArtLoader.setAudioEmptyStateController(controller)
    }

    /** Delegates slideshow bias to the preload helper's prefetch queue. */
    fun setSlideshowBias(enabled: Boolean) {
        imagePreloadHelper.setSlideshowBias(enabled)
    }

    /**
     * Set stereo crop mode for 3D still images, applied on the next [displayImage].
     * SBS crops to the right half, OU to the bottom half, MONO = no crop.
     */
    fun setStereoMode(mode: StereoMode) {
        currentStereoMode = mode
    }

    /** Toggle the panel single-eye crop master flag for 3D images. Caller (PlayerManagerInitializer) is responsible for re-displaying the current image so the toggle takes effect without a fresh navigation. */
    fun setPanelStereoSingleEyeEnabled(enabled: Boolean) {
        panelStereoSingleEyeEnabled = enabled
    }

    /**
     * Crops a stereo still image to one eye when the panel single-eye setting is on. The
     * signature carries the mode so a mode flip never reuses the uncropped decode. GIF requests
     * are typed differently and never reach here, so animated stereo stays uncropped.
     */
    private fun RequestBuilder<Drawable>.withStereoCrop(baseCacheKey: String): RequestBuilder<Drawable> {
        val mode = currentStereoMode
        val isStereo = mode == StereoMode.SBS_FULL || mode == StereoMode.SBS_HALF || mode == StereoMode.OU
        if (!isStereo || !panelStereoSingleEyeEnabled) return this
        panelStereoSingleEyeNotifier.notifyIfFirstThisSession(binding.root.context.applicationContext)
        return signature(ObjectKey("${baseCacheKey}_stereo_${mode.name}"))
            .transform(StereoImageCropTransformation(mode))
    }

    /** Enable or disable the dynamic background extension effect. When enabled, a [DynamicBackgroundProcessor] is created and attached to [ivDynamicBackground]. When disabled, the processor is cleared and the background view is hidden. NOTE: [binding.ivDynamicBackground] must exist in the layout (it is always added, just gone by default). */
    fun setDynamicBackgroundEnabled(enabled: Boolean) {
        isDynamicBackgroundEnabled = enabled
        if (enabled) {
            if (dynamicBackgroundProcessor == null) {
                dynamicBackgroundProcessor = DynamicBackgroundProcessor(
                    backgroundView = binding.ivDynamicBackground,
                    coroutineScope = lifecycleScope
                ).also { it.setHaloSettings(letterboxHaloSettings) }
            }
        } else {
            dynamicBackgroundProcessor?.clear()
            // Keep the processor instance to avoid re-creation churn on rapid toggles
        }
    }

    /** S3702: the LETTERBOX-HALO options; kept here so a processor created later starts with them. */
    fun setLetterboxHaloSettings(settings: LetterboxHaloSettings) {
        letterboxHaloSettings = settings
        dynamicBackgroundProcessor?.setHaloSettings(settings)
    }

    /** Explicitly clear dynamic background lines. Called when switching to video playback so stale image lines don't persist until the first video frame is ready. */
    fun clearDynamicBackground() {
        dynamicBackgroundProcessor?.clear()
    }

    /** Cancel all in-flight image loads and clear image views immediately. Must be called when transitioning FROM image TO video/audio so that: 1. Stale Glide callbacks cannot re-apply the dynamic background after clear. 2. photoView / imageView don't hold large bitmaps while video is playing. */
    fun clearForVideoTransition() {
        isInImageDisplayMode = false

        // Cancel any in-flight Glide requests to prevent stale onResourceReady callbacks
        // from re-showing the dynamic background after we clear it.
        try {
            val appContext = binding.root.context.applicationContext
            Glide.with(appContext).clear(binding.imageView)
            Glide.with(appContext).clear(binding.photoView)
        } catch (e: Exception) {
            Timber.w(e, "ImageLoadingManager.clearForVideoTransition: Error clearing Glide requests")
        }
        binding.imageView.setImageDrawable(null)
        binding.photoView.setImageDrawable(null)

        // Clear blurred background so stripes from the previous image are not visible
        // in the video player pillarbox areas.
        dynamicBackgroundProcessor?.clear()

        // S0704: video transition clears only the image source - OCR/FILE_LIST etc. stay owned by
        // their flows (NOT clearAll). reset() also cancels the pending 1s show + 30s safety.
        loadingIndicatorCoordinator.reset(LoadingSource.IMAGE_GLIDE)
    }

    /**
     * Trigger dynamic background processing from a decoded video frame bitmap. Called by
     * [VideoPlayerManager] (via [PlayerMediaLoaderManager]) on first frame rendered. No-op when
     * dynamic background is disabled.
     */
    fun triggerVideoBackground(bitmap: android.graphics.Bitmap, isPlaceholder: Boolean) {
        if (!isDynamicBackgroundEnabled) return
        // DynamicBackgroundProcessor uses the live mediaContentArea size and defers until layout if 0.
        val w = binding.mediaContentArea.width
        val h = binding.mediaContentArea.height
        dynamicBackgroundProcessor?.processFromBitmap(bitmap, w, h)
        binding.ivDynamicBackground.contentDescription = if (isPlaceholder) {
            binding.root.context.getString(R.string.poster_thumbnail_unavailable)
        } else {
            null
        }
    }

    /** Cleanup all resources - cancel Glide requests and pending handlers. Called from PlayerLifecycleManager.onDestroy() to prevent memory leaks. */
    fun cleanup() {
        // Cancel any dynamic background processing
        dynamicBackgroundProcessor?.clear()

        // S0704: destroy-time teardown - drop every source and pending spinner work.
        loadingIndicatorCoordinator.clearAll()

        // Cancel all Glide requests (use applicationContext to avoid destroyed activity error)
        try {
            val appContext = binding.root.context.applicationContext
            Glide.with(appContext).clear(binding.imageView)
            Glide.with(appContext).clear(binding.photoView)
        } catch (e: Exception) {
            Timber.w(e, "ImageLoadingManager: Error clearing Glide requests")
        }

        // Cancel all preload jobs and clear prefetch queue
        imagePreloadHelper.cleanup()
        animatedImageController.release()
        currentIsAnimatedContent = false
        callback.setAnimatedBadgeVisible(false)
        dynamicBackgroundProcessor = null
    }

    /** Called from Activity onPause(): pauses animation and cancels the in-flight photo load. */
    fun onPause() {
        animatedImageController.onPause()
        try {
            Glide.with(binding.root.context.applicationContext).clear(binding.photoView)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "ImageLoadingManager: Error clearing Glide request on pause")
        }
    }

    /** Called from Activity onResume(). */
    fun onResume() {
        animatedImageController.onResume()
    }

    fun isCurrentAnimatedContent(): Boolean = currentIsAnimatedContent && animatedImageController.hasAnimatedDrawable()

    fun isAnimatedPlaybackPaused(): Boolean = animatedImageController.isPlaybackPaused()

    fun toggleAnimatedPlayback(): Boolean? {
        val paused = animatedImageController.togglePlayback()
        if (paused != null) {
            callback.setAnimatedBadgeVisible(currentIsAnimatedContent)
        }
        return paused
    }

    fun hideAnimatedBadge() {
        currentIsAnimatedContent = false
        callback.setAnimatedBadgeVisible(false)
    }

    /** Re-evaluate and apply scale type after device rotation. Called when configuration changes (portrait ↔ landscape) to update the scale type for the currently displayed image without reloading it. */
    fun reEvaluateScaleTypeOnRotation() {
        lifecycleScope.launch {
            try {
                val settings = settingsRepository.getSettings().first()

                // Get current device dimensions (API 28+ compatible)
                val (deviceWidth, deviceHeight) = WindowMetricsCompat.getScreenSize(
                    callback.getWindowManager()
                )

                // Determine which view is currently visible
                val targetView = when {
                    binding.imageView.isVisible -> binding.imageView
                    binding.photoView.isVisible -> binding.photoView
                    else -> null
                }

                targetView?.let { view ->
                    val drawable = view.drawable
                    if (drawable != null) {
                        val imageWidth = drawable.intrinsicWidth
                        val imageHeight = drawable.intrinsicHeight

                        if (imageWidth > 0 && imageHeight > 0) {
                            val isFullscreenOrSlideshow = !callback.isShowingCommandPanel() || callback.isSlideshowActive()

                            val scaleType = ImageDisplayUtils.determineImageScaleType(
                                cropImagesToFullscreen = settings.cropImagesToFullscreen,
                                isFullscreenOrSlideshow = isFullscreenOrSlideshow,
                                imageWidth = imageWidth,
                                imageHeight = imageHeight,
                                deviceWidth = deviceWidth,
                                deviceHeight = deviceHeight
                            )

                            view.scaleType = scaleType
                        }
                    }
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("ImageLoadingManager: Error re-evaluating scale type on rotation")
            }
        }
    }

    /**
     * S0995: set the session frame rotation and apply it to whichever image view is live. Called on
     * the rotate command tap; the stored angle is re-applied after each subsequent image load so the
     * rotation carries to the next file. Pure visual - no bitmap edit, no screen sensor.
     */
    fun applyRotation(angle: Int) {
        sessionRotationAngle = angle
        applyRotationToCurrentView()
    }

    /**
     * Apply [sessionRotationAngle] to the visible image view. PhotoView recomputes its fit around the
     * rotation via its matrix; the plain ImageView needs an explicit down-scale at 90/270 because
     * fitCenter does not swap the width/height fit basis for a [View.rotation] of a quarter turn.
     */
    private fun applyRotationToCurrentView() {
        val angle = sessionRotationAngle.toFloat()
        when {
            binding.photoView.isVisible -> binding.photoView.setRotationTo(angle)
            binding.imageView.isVisible -> {
                val view = binding.imageView
                view.rotation = angle
                view.scaleX = 1f
                view.scaleY = 1f
                if (sessionRotationAngle % HALF_TURN_DEGREES == 0) return
                val vw = view.width.toFloat()
                val vh = view.height.toFloat()
                if (vw <= 0f || vh <= 0f) {
                    // View not laid out yet - retry once dimensions are known.
                    view.post { applyRotationToCurrentView() }
                    return
                }
                // Rotated a quarter turn, the view's footprint is vh wide x vw tall; scale it down so
                // that footprint fits back inside the vw x vh slot with aspect preserved (no crop).
                val fitScale = minOf(vw / vh, vh / vw)
                view.scaleX = fitScale
                view.scaleY = fitScale
            }
        }
    }

    /** Retries [path] over the network even when its resource is marked unavailable. */
    fun retryFromNetwork(path: String) {
        forceNetworkRetryPath = path
        displayImage(path)
    }

    // Display image in ImageView or PhotoView based on settings
    fun displayImage(path: String) {
        isInImageDisplayMode = true
        // Reset the zoom-ready flag so load-time PhotoView scale events are not
        // treated as intentional user zoom gestures on the new image.
        isPhotoViewImageLoaded = false
        cacheOnlyUnreachablePath = null
        if (forceNetworkRetryPath != path) {
            forceNetworkRetryPath = null
        }
        Timber.i("ImageLoadingManager.displayImage: START - path=$path")
        LoggingHelper.updateDebugMirrorTargetFromPath(path)

        // Log memory state BEFORE loading new image
        logMemoryStats("BEFORE displayImage")

        // NOTE: Do NOT clear imageView/photoView before loading new image!
        // This causes a brief black screen flash between slides.
        // Glide will automatically replace the image when the new one is ready.
        // Memory cleanup happens when the new request completes and replaces the old bitmap.

        // Smart cancellation: only cancel jobs for files no longer adjacent to the new position
        val nextAdjacentPaths = callback.getAdjacentFiles().map { it.path }.toSet()
        val cancelledCount = imagePreloadHelper.cancelStaleJobsForPaths(nextAdjacentPaths)

        // S0704: cancel any pending show/safety from the previous request and drop the IMAGE_GLIDE
        // source. A fresh delayed show + safety are armed below once the new load actually starts.
        loadingIndicatorCoordinator.reset(LoadingSource.IMAGE_GLIDE)

        // Skip if activity is being destroyed
        if (callback.isFinishing() || callback.isDestroyed()) {
            return
        }

        callback.releasePlayer()
        animatedImageController.prepareForNewContent()
        binding.playerView.isVisible = false

        // Do NOT clear the dynamic background here. Clearing synchronously at the start of a transition produces a visible "draw -> erase -> draw" flash: old strips disappear immediately, then the screen has no strips while Glide decodes the new image and DynamicBackgroundProcessor builds the new bitmap on Dispatchers.Default. Keep the previous strips on screen and let applyBackground() swap them atomically when the new bitmap is ready. Hard clears for video/audio transitions and cleanup remain in clearForVideoTransition() / cleanup().

        // Hide audio-related views (including any active empty-state animation)
        audioCoverArtLoader.hideEmptyState()
        binding.audioCoverArtView.isVisible = false
        safeViews.audioTouchZonesOverlay.isVisible = false
        binding.audioInfoOverlay.isVisible = false
        safeViews.pdfControlsLayout.isVisible = false
        safeViews.textViewerContainer.isVisible = false

        // Hide text action buttons (they are for TXT files only)
        binding.btnCopyTextCmd.isVisible = false
        binding.btnEditTextCmd.isVisible = false
        binding.btnTranslateTextCmd.isVisible = false
        binding.btnSearchTextCmd.isVisible = false

        // Hide PDF action buttons (they are for PDF files only)
        binding.btnGoogleLensPdfCmd.isVisible = false
        binding.btnOcrPdfCmd.isVisible = false
        binding.btnTranslatePdfCmd.isVisible = false
        binding.btnSearchPdfCmd.isVisible = false

        // Hide EPUB action buttons (they are for EPUB files only)
        binding.btnSearchEpubCmd.isVisible = false
        binding.btnTranslateEpubCmd.isVisible = false

        // Hide EPUB WebView and controls (they are for EPUB files only)
        binding.epubWebView.isVisible = false
        safeViews.epubControlsLayout.isVisible = false

        // S0704: show the spinner after 1s if the load has not resolved, with a 30s safety net that
        // also surfaces the load-timeout toast (preserved from the legacy hideLoadingSafetyRunnable).
        loadingIndicatorCoordinator.showDelayed(LoadingSource.IMAGE_GLIDE)
        loadingIndicatorCoordinator.armSafetyTimeout(LoadingSource.IMAGE_GLIDE) {
            if (!callback.isDestroyed()) {
                callback.showToast(binding.root.context.getString(R.string.msg_loading_timeout))
            }
        }

        val currentFile = callback.getCurrentFile()
        val resource = callback.getCurrentResource()
        val pathExtension = path.substringAfterLast('.', "").lowercase()
        if (pathExtension == "webp") {
            val source = when {
                path.startsWith("cloud://") -> "cloud"
                path.startsWith("smb://") -> "smb"
                path.startsWith("sftp://") -> "sftp"
                path.startsWith("ftp://") -> "ftp"
                else -> "local"
            }
            Timber.i(
                "WebP display request: file=${currentFile?.name ?: File(path).name}, source=$source, mediaType=${currentFile?.type ?: resource?.type ?: "unknown"}"
            )
        }

        // Pre-flight: HEIC/HEIF needs API 28+, AVIF needs API 31+, JXL has no framework decoder.
        // Show a clear message instead of letting Glide fail silently.
        val unsupportedMessage =
            HeifSupportUtils.unsupportedFormatMessage(binding.root.context, pathExtension)
        if (unsupportedMessage != null) {
            loadingIndicatorCoordinator.reset(LoadingSource.IMAGE_GLIDE)
            Timber.w("ImageLoadingManager: ${pathExtension.uppercase()} not supported on this device")
            callback.showError(unsupportedMessage)
            return
        }

        // Get settings to determine which view to use
        lifecycleScope.launch {
            val settings = settingsRepository.getSettings().first()
            if (settings.rendererMigrationEnabled) {
                Timber.i(
                    "ImageLoadingManager: rendererMigrationEnabled=true " +
                        "(boundary active, legacy rendering path remains in use)"
                )
            }
            // During slideshow, force size limit to prevent OOM crashes
            val isSlideshowActive = callback.isSlideshowActive()
            val isAnimatedContent = animatedImageController.isAnimatedContent(currentFile, path)
            // S1026: badge + play/pause key on the DECODED drawable (resource is Animatable), set by
            // the Glide listeners, not on file extension - a static .webp must show no badge and a
            // no-op toggle. Extension still selects PhotoView so animated files keep gesture routing.
            currentIsAnimatedContent = false
            callback.setAnimatedBadgeVisible(false)
            val usePhotoView = isAnimatedContent || (settings.loadFullSizeImages && currentFile != null && !isSlideshowActive)
            if (pathExtension == "webp") {
                Timber.i(
                    "WebP display mode: animated=$isAnimatedContent, usePhotoView=$usePhotoView, slideshow=$isSlideshowActive"
                )
            }

            // Switch visibility between ImageView and PhotoView
            binding.imageView.isVisible = !usePhotoView
            binding.photoDualSurfaceContainer?.isVisible = usePhotoView
            binding.photoView.isVisible = usePhotoView
            // Configure PhotoView gestures based on loadFullSizeImages setting
            if (usePhotoView) {
                binding.photoView.apply {
                    if (settings.loadFullSizeImages) {
                        // Full gestures mode: zoom, pan, rotation, double-tap
                        // PhotoView supports all gestures by default when scale limits allow it
                        minimumScale = 1.0f // Original size
                        mediumScale = 2.0f // Not used (we override tap gestures)
                        maximumScale = 5.0f // Maximum zoom

                        // NOTE: OnDoubleTapListener is set once in setupGestureDetector()
                        // Do NOT reset it here - it handles touch zones + custom zoom logic
                    } else {
                        // Rotation-only mode: disable zoom by setting all scales to 1.0f
                        // PhotoView rotation is always available (two-finger gesture)
                        minimumScale = 1.0f
                        mediumScale = 1.0f // Disable zoom on double-tap
                        maximumScale = 1.0f // Disable pinch zoom
                    }

                    // Add matrix change listener for debug logging
                    // LETTERBOX-BARS host condition: no bars under a photo zoomed past fit. The matrix
                    // listener also sees the non-animated reset to fit, which the scale listener does not.
                    setOnMatrixChangeListener { _ ->
                        dynamicBackgroundProcessor?.setZoomed(scale > minimumScale + ZOOM_FIT_TOLERANCE)
                    }

                    // Scale change listener: detect real user zoom gestures. isPhotoViewImageLoaded guards against load-time auto-scale events fired by PhotoView when the image first arrives from Glide. scaleFactor is the per-frame delta (1.0 = no change); a meaningful pinch gesture produces values well outside a tiny rounding band.
                    setOnScaleChangeListener { scaleFactor, focusX, focusY ->
                        if (isPhotoViewImageLoaded && kotlin.math.abs(scaleFactor - 1.0f) > 0.02f) {
                            // Real user pinch-zoom - notify overlay manager
                            onZoomInteraction?.invoke()
                        }
                    }
                }
            }

            // NOTE: Button visibility (btnTranslateImageCmd, btnOcrImageCmd, etc.) is now managed
            // by CommandPanelController.updateCommandAvailability() to ensure proper landscape/portrait handling

            // Hide deprecated overlay buttons (moved to command panel)
            safeViews.btnTranslateImage.isVisible = false
            safeViews.btnGoogleLensImage.isVisible = false
            safeViews.btnOcrImage.isVisible = false

            // ALWAYS hide View-based touch zone overlays
            // TouchZoneGestureManager handles ALL touch detection via gesture listeners
            // - Command panel mode: 3-zone via handleCommandPanelTouchZones()
            // - Fullscreen mode: 9-zone via handleTouchZone()
            safeViews.touchZonesOverlay.isVisible = false
            safeViews.touchZones3Overlay.isVisible = false

            // Determine target view for image loading
            val targetView = if (usePhotoView) binding.photoView else binding.imageView

            // Determine scale type based on crop setting and orientation match
            val isFullscreenOrSlideshow = !callback.isShowingCommandPanel() || isSlideshowActive
            // Get device dimensions (API 28+ compatible)
            val (deviceWidth, deviceHeight) = WindowMetricsCompat.getScreenSize(
                callback.getWindowManager()
            )

            // Store context for scale type determination in onResourceReady
            val isCropEditMode = callback.isImageCropEditMode()
            currentCropSetting = settings.cropImagesToFullscreen && !isCropEditMode
            currentIsFullscreenOrSlideshow = isFullscreenOrSlideshow
            currentDeviceWidth = deviceWidth
            currentDeviceHeight = deviceHeight
            currentTargetView = targetView

            // Apply initial scale type based on settings
            // Note: This is a heuristic - we don't have image dimensions yet
            // The actual scale type will be re-evaluated in onResourceReady when we have image dims
            val initialScaleType = if (currentCropSetting && isFullscreenOrSlideshow) {
                android.widget.ImageView.ScaleType.CENTER_CROP
            } else {
                android.widget.ImageView.ScaleType.FIT_CENTER
            }
            targetView.scaleType = initialScaleType

            // NOTE: Touch listeners are NOT set here anymore - they are configured once
            // in PlayerActivity.setupTouchZones() and must NOT be overwritten.
            // The imageTouchGestureDetector in PlayerActivity handles 9-zone touch detection.

            // Determine actual resource type from path prefix (for Favorites with mixed sources)
            val actualResourceType = when {
                path.startsWith("cloud://") -> ResourceType.CLOUD
                path.startsWith("smb://") -> ResourceType.SMB
                path.startsWith("sftp://") -> ResourceType.SFTP
                path.startsWith("ftp://") -> ResourceType.FTP
                else -> resource?.type ?: ResourceType.LOCAL
            }

            // Check if this is a cloud resource
            // During slideshow, always limit size to prevent OOM
            val effectiveLoadFullSize = settings.loadFullSizeImages && !isSlideshowActive
            if (currentFile != null && actualResourceType == ResourceType.CLOUD) {
                loadCloudImage(path, currentFile, targetView, effectiveLoadFullSize, isSlideshowActive)
            } else if (currentFile != null &&
                (actualResourceType == ResourceType.SMB || actualResourceType == ResourceType.SFTP || actualResourceType == ResourceType.FTP)
            ) {
                loadNetworkImage(path, currentFile, resource, targetView, effectiveLoadFullSize, isSlideshowActive)
            } else {
                loadLocalImage(path, currentFile, targetView, effectiveLoadFullSize, isSlideshowActive)
            }

            // Start prefetching adjacent images immediately (don't wait for current image to load).
            // Skip prefetch when the folder is already known unreachable to avoid pointless timeouts.
            if (resource?.isAvailable != false) {
                preloadNextImageIfNeeded()
            }

            callback.updateSlideShow()
        }
    }

    private suspend fun loadCloudImage(
        path: String,
        currentFile: MediaFile,
        targetView: android.widget.ImageView,
        loadFullSize: Boolean,
        isSlideshowActive: Boolean = false
    ) {
        // Provider, account and file id come from the location: Google Drive and OneDrive use the id in
        // the last segment, Dropbox the rooted path. Always load the full image in the player (never a
        // thumbnail); resolution limiting is done via Glide's override() if needed.
        val thumbnailData = CloudThumbnailData.forLocation(path, currentFile.thumbnailUrl, loadFullImage = true)

        val isGif = currentFile.type == MediaType.GIF || path.endsWith(".gif", ignoreCase = true)

        if (isGif) {
            val gifRequest = Glide.with(binding.root.context)
                .asGif()
                .load(thumbnailData)
                .diskCacheStrategy(DiskCacheStrategy.ALL)
                .priority(Priority.IMMEDIATE)

            val finalGifRequest = if (!loadFullSize || memoryTier == MemoryTier.LOW) {
                val maxDimension = if (memoryTier == MemoryTier.LOW) 1280 else 1920
                gifRequest.override(maxDimension, maxDimension)
            } else {
                gifRequest
            }

            finalGifRequest
                .listener(createGifGlideListener())
                .into(targetView)
            return
        }

        val glideRequest = Glide.with(binding.root.context)
            .load(thumbnailData)
            .diskCacheStrategy(DiskCacheStrategy.RESOURCE) // Cache decoded image, not source stream
            .priority(Priority.IMMEDIATE)
            .withStereoCrop(path)

        // Apply memory-aware optimizations for LOW tier devices
        val optimizedRequest = glideRequest
            .format(decodeFormatResolver.decodeFormat())
            .let { request ->
                if (memoryTier == MemoryTier.LOW) {
                    request.dontAnimate()
                } else {
                    request
                }
            }

        // Apply size limit if loadFullSizeImages is false (limit to 1920px max dimension)
        // For LOW tier, always limit size regardless of loadFullSize setting
        val finalRequest = if (!loadFullSize || memoryTier == MemoryTier.LOW) {
            val maxDimension = if (memoryTier == MemoryTier.LOW) 1280 else 1920
            optimizedRequest.override(maxDimension, maxDimension)
        } else {
            // Load original size for zooming
            optimizedRequest
        }

        // In slideshow mode skip crossfade so image and edge-strips appear simultaneously.
        val cloudTransition = if (isSlideshowActive || !AnimationPolicy.isAnimationAllowed) {
            DrawableTransitionOptions.withCrossFade(0)
        } else {
            DrawableTransitionOptions.withCrossFade(150)
        }

        // Show cached thumbnail immediately while full image downloads (eliminates black flash).
        // The thumbnail was already loaded in BrowseActivity → Glide disk cache hit = instant.
        val hasThumbnail = thumbnailData.thumbnailUrl.isNotBlank() &&
            thumbnailData.cloudProvider == CloudProvider.GOOGLE_DRIVE
        if (hasThumbnail) {
            val thumbData = thumbnailData.copy(loadFullImage = false)
            val thumbRequest = Glide.with(binding.root.context)
                .load(thumbData)
                .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
                .priority(Priority.LOW)
                .override(Target.SIZE_ORIGINAL, Target.SIZE_ORIGINAL)
            finalRequest
                .thumbnail(thumbRequest)
                .transition(cloudTransition)
                .listener(createGlideListener())
                .into(targetView)
        } else {
            finalRequest
                .transition(cloudTransition)
                .listener(createGlideListener())
                .into(targetView)
        }
    }

    private suspend fun loadNetworkImage(
        path: String,
        currentFile: MediaFile,
        resource: com.sza.fastmediasorter.domain.model.MediaResource?,
        targetView: android.widget.ImageView,
        loadFullSize: Boolean,
        isSlideshowActive: Boolean = false
    ) {
        // Network image loading

        // Use NetworkFileData for Glide to load via NetworkFileModelLoader
        val networkData = NetworkFileData(
            path = path,
            credentialsId = currentFile.resourceId?.let { callback.getCredentialsIdForResource(it) }
                ?: resource?.credentialsId,
            loadFullImage = true,
            highPriority = true,
            size = currentFile.size,
            createdDate = currentFile.createdDate
        )
        val cacheKey = networkData.getCacheKey()

        val cacheOnly = resolveNetworkCacheOnly(path, resource)
        val isGif = currentFile.type == MediaType.GIF || path.endsWith(".gif", ignoreCase = true)

        if (isGif) {
            val gifRequest = Glide.with(binding.root.context)
                .asGif()
                .load(networkData)
                .signature(ObjectKey(cacheKey))
                .diskCacheStrategy(DiskCacheStrategy.ALL)
                .onlyRetrieveFromCache(cacheOnly)

            val finalGifRequest = if (!loadFullSize || memoryTier == MemoryTier.LOW) {
                val (screenWidth, screenHeight) = WindowMetricsCompat.getScreenSize(
                    callback.getWindowManager()
                )
                val (targetWidth, targetHeight) = if (memoryTier == MemoryTier.LOW) {
                    Pair((screenWidth * 0.75).toInt(), (screenHeight * 0.75).toInt())
                } else {
                    Pair(screenWidth, screenHeight)
                }
                gifRequest.override(targetWidth, targetHeight)
            } else {
                gifRequest
            }

            finalGifRequest
                .listener(createGifGlideListener())
                .into(targetView)
            return
        }

        val glideRequest = Glide.with(binding.root.context)
            .load(networkData)
            .signature(ObjectKey(cacheKey))
            .diskCacheStrategy(DiskCacheStrategy.ALL) // Cache both source and decoded for persistence
            .onlyRetrieveFromCache(cacheOnly)
            .withStereoCrop(cacheKey)

        // Apply memory-aware optimizations for LOW tier devices
        val optimizedRequest = glideRequest
            .format(decodeFormatResolver.decodeFormat())
            .let { request ->
                if (memoryTier == MemoryTier.LOW) {
                    request.dontAnimate()
                } else {
                    request
                }
            }

        // Apply size limit if loadFullSizeImages is false
        // For LOW tier, always limit size regardless of loadFullSize setting
        val finalRequest = if (!loadFullSize || memoryTier == MemoryTier.LOW) {
            // Limit to screen size to save memory (API 28+ compatible)
            val (screenWidth, screenHeight) = WindowMetricsCompat.getScreenSize(
                callback.getWindowManager()
            )
            // For LOW tier, reduce resolution by 25%
            val (targetWidth, targetHeight) = if (memoryTier == MemoryTier.LOW) {
                Pair((screenWidth * 0.75).toInt(), (screenHeight * 0.75).toInt())
            } else {
                Pair(screenWidth, screenHeight)
            }
            optimizedRequest.override(targetWidth, targetHeight)
        } else {
            // Load original size for zooming
            optimizedRequest
        }

        // In slideshow mode skip crossfade so image and edge-strips appear simultaneously.
        val networkTransition = if (isSlideshowActive || !AnimationPolicy.isAnimationAllowed) {
            DrawableTransitionOptions.withCrossFade(0)
        } else {
            DrawableTransitionOptions.withCrossFade(150)
        }
        finalRequest
            .transition(networkTransition)
            .listener(createGlideListener())
            .into(targetView)
    }

    private fun resolveNetworkCacheOnly(
        path: String,
        resource: com.sza.fastmediasorter.domain.model.MediaResource?,
    ): Boolean {
        val forceNetwork = forceNetworkRetryPath == path
        if (forceNetwork) forceNetworkRetryPath = null
        val cacheOnly = resource?.isAvailable == false && !forceNetwork
        cacheOnlyUnreachablePath = if (cacheOnly) path else null
        return cacheOnly
    }

    private suspend fun loadLocalImage(
        path: String,
        currentFile: MediaFile?,
        targetView: android.widget.ImageView,
        loadFullSize: Boolean,
        isSlideshowActive: Boolean = false
    ) {
        // Local file - support both file:// paths and content:// URIs

        // Check file existence before loading
        // S3790: the SAF document query is a binder IPC to the provider - the probe suspends on
        // IO inside utils/SafDocumentProbe, so the main dispatcher only awaits the verdict.
        // S3884: the local stat calls are disk I/O as well - one IO hop answers existence and
        // readability together; a content:// path never consults the local readability flag.
        val (fileExists, localReadable) = if (path.startsWith("content://")) {
            val safExists = try {
                SafDocumentProbe.exists(binding.root.context, Uri.parse(path))
            } catch (e: Exception) {
                e.errorUnlessCancellation("ImageLoadingManager: Error checking SAF URI existence: $path")
                false
            }
            safExists to true
        } else {
            LocalFileProbe.query(File(path)) { file -> file.exists() to file.canRead() }
        }

        if (!fileExists) {
            Timber.w("ImageLoadingManager: File does not exist, showing error: $path")
            loadingIndicatorCoordinator.reset(LoadingSource.IMAGE_GLIDE)
            if (!callback.isDestroyed()) {
                callback.showError(
                    binding.root.context.getString(R.string.file_not_found_name, currentFile?.name ?: path)
                )
            }
            return
        }

        val data: Any = if (path.startsWith("content://")) {
            Uri.parse(path)
        } else if (!localReadable && !currentFile?.contentUri.isNullOrEmpty()) {
            Uri.parse(currentFile!!.contentUri)
        } else {
            File(path)
        }
        val cacheKey = "${path}_${currentFile?.size}"

        val isGif = currentFile?.type == MediaType.GIF || path.endsWith(".gif", ignoreCase = true)

        if (isGif) {
            val gifRequest = Glide.with(binding.root.context)
                .asGif()
                .load(data)
                .signature(ObjectKey(cacheKey))
                .diskCacheStrategy(DiskCacheStrategy.ALL)

            val finalGifRequest = if (!loadFullSize || memoryTier == MemoryTier.LOW) {
                val (screenWidth, screenHeight) = WindowMetricsCompat.getScreenSize(
                    callback.getWindowManager()
                )
                val (targetWidth, targetHeight) = if (memoryTier == MemoryTier.LOW) {
                    Pair((screenWidth * 0.75).toInt(), (screenHeight * 0.75).toInt())
                } else {
                    Pair(screenWidth, screenHeight)
                }
                gifRequest.override(targetWidth, targetHeight)
            } else {
                gifRequest
            }

            finalGifRequest
                .listener(createGifGlideListener())
                .into(targetView)
            return
        }

        val glideRequest = Glide.with(binding.root.context)
            .load(data)
            .signature(ObjectKey(cacheKey))
            .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
            .withStereoCrop(cacheKey)

        // Apply memory-aware optimizations for LOW tier devices
        val optimizedRequest = glideRequest
            .format(decodeFormatResolver.decodeFormat())
            .let { request ->
                if (memoryTier == MemoryTier.LOW) {
                    request.dontAnimate()
                } else {
                    request
                }
            }

        // Apply size limit if loadFullSizeImages is false
        // For LOW tier, always limit size regardless of loadFullSize setting
        val finalRequest = if (!loadFullSize || memoryTier == MemoryTier.LOW) {
            // Limit to screen size to save memory (API 28+ compatible)
            val (screenWidth, screenHeight) = WindowMetricsCompat.getScreenSize(
                callback.getWindowManager()
            )
            // For LOW tier, reduce resolution by 25%
            val (targetWidth, targetHeight) = if (memoryTier == MemoryTier.LOW) {
                Pair((screenWidth * 0.75).toInt(), (screenHeight * 0.75).toInt())
            } else {
                Pair(screenWidth, screenHeight)
            }
            optimizedRequest.override(targetWidth, targetHeight)
        } else {
            // Load original size for zooming
            optimizedRequest
        }

        // In slideshow mode skip crossfade so image and edge-strips appear simultaneously.
        val localTransition = if (isSlideshowActive || !AnimationPolicy.isAnimationAllowed) {
            DrawableTransitionOptions.withCrossFade(0)
        } else {
            DrawableTransitionOptions.withCrossFade(150)
        }
        finalRequest
            .transition(localTransition)
            .listener(createGlideListener())
            .into(targetView)
    }

    private val glideListeners by lazy {
        ImageLoadingGlideListeners(
            binding = binding,
            callback = callback,
            animatedImageController = animatedImageController,
            loadingIndicatorCoordinator = loadingIndicatorCoordinator,
            getCurrentTargetView = { currentTargetView },
            getCurrentCropSetting = { currentCropSetting },
            getCurrentIsFullscreenOrSlideshow = { currentIsFullscreenOrSlideshow },
            getCurrentDeviceWidth = { currentDeviceWidth },
            getCurrentDeviceHeight = { currentDeviceHeight },
            getIsDynamicBackgroundEnabled = { isDynamicBackgroundEnabled },
            getIsInImageDisplayMode = { isInImageDisplayMode },
            getDynamicBackgroundProcessor = { dynamicBackgroundProcessor },
            setCurrentIsAnimatedContent = { currentIsAnimatedContent = it },
            setPhotoViewImageLoaded = { isPhotoViewImageLoaded = it },
            logMemoryStats = ::logMemoryStats,
            // S0995: re-apply the session rotation once the new image is bound so it carries to the next file.
            reapplyRotation = ::applyRotationToCurrentView,
        ).apply {
            consumeCacheOnlyUnreachablePath = {
                val pending = cacheOnlyUnreachablePath
                cacheOnlyUnreachablePath = null
                pending
            }
            getModelPath = { model -> (model as? NetworkFileData)?.path }
        }
    }

    private fun createGlideListener(): RequestListener<Drawable> = glideListeners.createDrawableListener()

    private fun createGifGlideListener(): RequestListener<com.bumptech.glide.load.resource.gif.GifDrawable> =
        glideListeners.createGifListener()

    private fun isNonCriticalNetworkImageError(exception: GlideException?): Boolean =
        ImageLoadingDiagnostics.isNonCriticalNetworkImageError(exception)

    fun preloadNextImageIfNeeded() = imagePreloadHelper.preloadNextImageIfNeeded()

    fun showAudioFileInfo(file: MediaFile?) = audioInfoHelper.showAudioFileInfo(file)

    fun updateAudioFormatInfo() = audioInfoHelper.updateAudioFormatInfo()

    fun loadAudioCoverArt(file: MediaFile) = audioCoverArtLoader.loadAudioCoverArt(file)

    fun updateButtonVisibility() {
        lifecycleScope.launch(Dispatchers.IO) {
            val settings = settingsRepository.getSettings().first()
            withContext(Dispatchers.Main) {
                // Only update if currently showing an image (not PDF/Video)
                if (binding.imageView.isVisible || binding.photoView.isVisible) {
                    // Only HIDE buttons if feature is disabled in settings
                    // CommandPanelController controls showing buttons based on orientation
                    if (!settings.enableTranslation) binding.btnTranslateImageCmd.isVisible = false
                    // Lens is ALWAYS_OFF by default (ShareTargetDefault); visible only when user explicitly opted in.
                    if ("lens" !in settings.enabledShareTargets) binding.btnGoogleLensImageCmd.isVisible = false
                    if (!settings.enableOcr) binding.btnOcrImageCmd.isVisible = false

                    // Hide deprecated overlay buttons
                    safeViews.btnTranslateImage.isVisible = false
                    safeViews.btnGoogleLensImage.isVisible = false
                    safeViews.btnOcrImage.isVisible = false
                }
            }
        }
    }

    /**
     * Logs current memory usage and Glide cache statistics for debugging memory leaks.
     * Call this before/after image loading to track memory consumption patterns.
     *
     * @param context Contextual description for the log entry (e.g., "BEFORE displayImage", "AFTER onResourceReady")
     */
    private fun logMemoryStats(context: String) =
        ImageLoadingDiagnostics.logMemoryStats(context, imagePreloadHelper.preloadJobCount)

    /** Clears Glide's memory cache; called periodically during a slideshow to keep bitmap memory bounded. */
    fun clearMemoryCache() {
        try {
            Glide.get(binding.root.context).clearMemory()
        } catch (e: Exception) {
            Timber.w(e, "ImageLoadingManager: Failed to clear memory cache")
        }
    }

    companion object {
        // S0995: 0 and 180 keep the width/height fit basis; 90 and 270 swap it (need scale compensation).
        private const val HALF_TURN_DEGREES = 180

        // PhotoView settles a fit-reset a hair off minimumScale; this band keeps that from reading as zoom.
        private const val ZOOM_FIT_TOLERANCE = 0.01f
    }
}
