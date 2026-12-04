package com.sza.fastmediasorter.ui.cameracapture.helpers

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.FragmentActivity
import com.bumptech.glide.Glide
import com.google.android.material.color.MaterialColors
import com.google.android.material.imageview.ShapeableImageView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.save.SaveFallbackNotifier
import com.sza.fastmediasorter.core.share.ShareableContent
import com.sza.fastmediasorter.data.capture.SaveResult
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.SaveCapturedMediaUseCase
import com.sza.fastmediasorter.ui.player.dispatch.StandalonePlayerDispatcherActivity
import com.sza.fastmediasorter.ui.share.SendToMenuManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.Locale

/**
 * S0844: owns the multi-capture "last saved result" (send-to menu, gallery thumbnail, open-last-
 * capture) for [com.sza.fastmediasorter.ui.cameracapture.CameraCaptureActivity]. Extracted from the
 * Activity to shed its detekt `LargeClass`/`TooManyFunctions` findings - the capture/recording state
 * machine itself stays on the Activity (S0844 non-goal); this class only reacts to a finished save.
 */
@Suppress("LongParameterList") // Host-supplied views and callbacks plus the factory's injected dependencies.
class CameraCaptureResultManager(
    private val activity: FragmentActivity,
    private val lifecycleScope: CoroutineScope,
    private val applicationScope: CoroutineScope,
    private val sessionManager: CameraCaptureSessionManager,
    private val settingsRepository: SettingsRepository,
    private val saveCapturedMedia: SaveCapturedMediaUseCase,
    private val saveFallbackNotifier: SaveFallbackNotifier,
    private val ioDispatcher: CoroutineDispatcher,
    private val sendToMenuManager: SendToMenuManager,
    private val galleryThumbnail: ShapeableImageView,
    private val sendToButton: View,
    private val onError: (Int) -> Unit,
) {

    /** File path or content URI of the last capture this device can show. */
    var lastSavedPath: String? = null
        private set
    var lastSavedMediaType: MediaType? = null
        private set

    private var highlightJob: Job? = null
    private var lastStartedSave = 0L
    private var lastAppliedSave = 0L

    init {
        // S1480: Glide builds itself on its first caller's thread, and building it reads
        // SharedPreferences and creates the cache directory - tens of milliseconds of disk work. This
        // screen is that first caller whenever the app is launched straight into capture (widget, edge
        // gesture, shortcut), so the cost landed on the shutter. Paid here instead, off the main
        // thread, while the user is still framing the shot.
        lifecycleScope.launch(ioDispatcher) {
            runCatching { Glide.get(activity.applicationContext) }
                .onFailure { Timber.w(it, "CameraCaptureResultManager: Glide warm-up failed") }
        }
    }

    /**
     * S0566/ADR-2: persist one capture of a stay-open session through the shared use-case, which
     * picks the destination, then surface the result as the gallery thumbnail. The scratch file belongs
     * to the saver, which keeps it when no folder took the capture; the camera is never finished here.
     *
     * S3867: the save runs on the application scope, so a recording finalized while the screen is
     * closing still reaches its destination; only the UI reaction is bound to the screen.
     */
    fun persistMultiCapture(file: File, isVideo: Boolean) {
        val sequence = ++lastStartedSave
        // Locals, not members: a network upload can outlast the screen, and the application-scope save
        // must not hold the destroyed activity for that long.
        val appContext = activity.applicationContext
        val saveChain = saveCapturedMedia
        val notifier = saveFallbackNotifier
        val save = applicationScope.async {
            val viewCopyDir = File(appContext.cacheDir, VIEW_COPY_DIR)
            saveChain(file, isVideo, viewCopyDir = viewCopyDir).also { saved ->
                // Told from here, not from the screen: a redirected capture is never silent, even when
                // the camera is already closed.
                saved.fallback?.let { notifier.notifyForeground(it.folderLabel, it.unavailableName) }
            }
        }
        lifecycleScope.launch {
            val saved = save.await()
            if (activity.isFinishing || activity.isDestroyed) return@launch
            when (saved.result) {
                is SaveResult.Success -> {
                    // Saves in a burst finish out of order; an older shot must not replace a newer one
                    // as the last result.
                    if (sequence < lastAppliedSave) return@launch
                    lastAppliedSave = sequence
                    showLastCapture(saved.openableLocation, isVideo)
                }
                else -> onError(R.string.camera_capture_error_save_generic)
            }
        }
    }

    private fun showLastCapture(location: String?, isVideo: Boolean) {
        lastSavedPath = location
        lastSavedMediaType = if (isVideo) MediaType.VIDEO else MediaType.IMAGE
        if (location == null) {
            // Nothing on this device holds the shot; the previous thumbnail would claim to be it.
            galleryThumbnail.visibility = View.GONE
        } else {
            showGalleryThumbnail(location)
        }
        updateSendToVisibility()
        flashSavedHighlight()
    }

    private fun showGalleryThumbnail(location: String) {
        galleryThumbnail.visibility = View.VISIBLE
        val model: Any = if (isContentUri(location)) location.toUri() else File(location)
        // S1317: the location is app-produced today (camera output), so this is defence in depth rather
        // than an observed failure - keeps the surface safe if its source ever widens.
        // fitCenter, not centerCrop: the square thumbnail must show the whole captured frame inscribed
        // in it, so the user recognises what was shot rather than its cropped middle.
        Glide.with(activity).load(model).fitCenter().dontAnimate().into(galleryThumbnail)
    }

    private fun isContentUri(location: String): Boolean = location.startsWith(CONTENT_URI_PREFIX)

    private data class OpenableCapture(val uri: Uri, val displayName: String)

    // A system-dialog folder hands back a content URI; everything else is a path this app exposes
    // through its own provider. Null when the capture is no longer there.
    private suspend fun resolveOpenable(location: String): OpenableCapture? = withContext(ioDispatcher) {
        if (isContentUri(location)) {
            val uri = location.toUri()
            DocumentFile.fromSingleUri(activity, uri)?.name?.let { OpenableCapture(uri, it) }
        } else {
            File(location).takeIf { it.exists() }?.let { file ->
                runCatching { FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file) }
                    .onFailure { Timber.w(it, "CameraCaptureResultManager: no provider uri for last capture") }
                    .getOrNull()
                    ?.let { OpenableCapture(it, file.name) }
            }
        }
    }

    /**
     * S1163: the system toast landed across the viewfinder in the system's own orientation, which read
     * badly once the camera was turned. A save is confirmed instead on the surface that has just
     * changed anyway - the last-shot thumbnail - by flashing its stroke. A burst cancels the pending
     * reset rather than queueing, so the stroke can never be left lit.
     */
    private fun flashSavedHighlight() {
        highlightJob?.cancel()
        highlightJob = lifecycleScope.launch {
            val density = galleryThumbnail.resources.displayMetrics.density
            val accent = MaterialColors.getColor(galleryThumbnail, androidx.appcompat.R.attr.colorPrimary)
            galleryThumbnail.strokeColor = ColorStateList.valueOf(accent)
            galleryThumbnail.strokeWidth = HIGHLIGHT_STROKE_DP * density
            delay(HIGHLIGHT_DURATION_MS)
            // Restore the layout's resting outline (1dp / camera_capture_control_stroke) rather than
            // clearing the stroke - criterion 3: the preview returns to its normal look, not stroke-less.
            val resting = ContextCompat.getColor(galleryThumbnail.context, R.color.camera_capture_control_stroke)
            galleryThumbnail.strokeColor = ColorStateList.valueOf(resting)
            galleryThumbnail.strokeWidth = RESTING_STROKE_DP * density
        }
    }

    fun updateSendToVisibility() {
        sendToButton.visibility = if (!sessionManager.isRecording() && lastSavedPath != null) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    fun openSendToMenu() {
        val location = lastSavedPath ?: return
        lifecycleScope.launch {
            val capture = resolveOpenable(location) ?: return@launch
            val settings = settingsRepository.getSettings().first()
            val mediaType = lastSavedMediaType ?: inferMediaType(File(capture.displayName))
            val content = ShareableContent(
                uris = listOf(capture.uri),
                mime = ShareableContent.mimeForMediaType(capture.displayName, mediaType),
                mediaType = mediaType,
                displayName = capture.displayName,
            )
            sendToMenuManager.show(activity, content, settings)
        }
    }

    private fun inferMediaType(file: File): MediaType {
        val ext = file.extension.lowercase(Locale.US)
        return when (ext) {
            "mp4", "mkv", "webm" -> MediaType.VIDEO
            else -> MediaType.IMAGE
        }
    }

    /**
     * S0566/§6.7: opens the most recent capture in the in-app player. Routes through
     * [StandalonePlayerDispatcherActivity] (resolves the media family from the URI and forwards to the
     * matching standalone host) instead of an implicit ACTION_VIEW the OS would hand to an external
     * gallery, keeping the user inside the app. A missing/unviewable file is logged, not fatal.
     */
    fun openLastCapture() {
        val location = lastSavedPath ?: return
        lifecycleScope.launch {
            val capture = resolveOpenable(location) ?: return@launch
            val intent = Intent(activity, StandalonePlayerDispatcherActivity::class.java)
                .setData(capture.uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { activity.startActivity(intent) }
                .onFailure { Timber.w(it, "CameraCaptureResultManager: failed to open last capture in player") }
        }
    }

    companion object {
        private const val VIEW_COPY_DIR = "camera_view_copy"
        private const val CONTENT_URI_PREFIX = "content:"

        // Wide enough to read against a busy frame, brief enough not to sit over the viewfinder.
        private const val HIGHLIGHT_STROKE_DP = 4f
        private const val HIGHLIGHT_DURATION_MS = 500L

        // The thumbnail's resting outline, matching activity_camera_capture.xml (btnGalleryThumbnail
        // app:strokeWidth="1dp"); restored after the highlight flash so the preview returns to normal.
        private const val RESTING_STROKE_DP = 1f
    }
}
