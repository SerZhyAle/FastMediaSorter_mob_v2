package com.sza.fastmediasorter.ui.cameracapture.helpers

import android.content.Intent
import android.view.View
import androidx.fragment.app.FragmentActivity
import com.google.android.material.imageview.ShapeableImageView
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.save.SaveFallbackNotifier
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.SaveCapturedMediaUseCase
import com.sza.fastmediasorter.ui.common.widget.OutlinedTextView
import com.sza.fastmediasorter.ui.share.SendToMenuManager
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * S1195: owns the camera host's domain dependencies - the settings it reads and writes and the capture
 * saving chain - so `CameraCaptureActivity` injects no repository or use case of its own (CLAUDE.md
 * Rule 3). The lifecycle-bound helpers it builds still receive their views and
 * scope from the host, which Hilt cannot supply.
 */
class CameraCaptureHelperFactory @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val saveCapturedMedia: SaveCapturedMediaUseCase,
    private val saveFallbackNotifier: SaveFallbackNotifier,
    private val getResources: GetResourcesUseCase,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
) {

    /** Current settings snapshot; the host reads geotag opt-in and the remembered aspect ratio from it. */
    suspend fun currentSettings(): AppSettings = settingsRepository.getSettings().first()

    /** S1066: remember the aspect ratio the settings dialog just applied. */
    suspend fun rememberAspectRatio(ratio: Int) {
        settingsRepository.updateSettings { it.copy(cameraAspectRatio = ratio) }
    }

    /** S1658: persist the encoded per-lens capture memory so the sets survive a restart. */
    suspend fun rememberLensSettings(encoded: String) {
        settingsRepository.updateSettings { it.copy(cameraLensSettings = encoded) }
    }

    /** Persist the preview grid overlay toggle state. */
    suspend fun rememberGridEnabled(enabled: Boolean) {
        settingsRepository.updateSettings { it.copy(cameraGridEnabled = enabled) }
    }

    /** Id of the folder chosen for this kind of capture, null for the camera folder. */
    suspend fun captureDestinationId(isVideo: Boolean): String? = currentSettings().let {
        if (isVideo) it.videoRecordingDestinationResourceId else it.cameraPhotosDestinationResourceId
    }

    /** Folders the saving chain can write to; anything else would only end in the fallback folder. */
    suspend fun captureDestinationCandidates(): List<MediaResource> = getResources().first().filter {
        val reachable = it.type == ResourceType.LOCAL || it.type.isNetworkResource
        reachable && CaptureDestinationPolicy.isUsableTarget(it)
    }

    suspend fun rememberCaptureDestination(isVideo: Boolean, resourceId: String?) {
        settingsRepository.updateSettings {
            if (isVideo) {
                it.copy(videoRecordingDestinationResourceId = resourceId)
            } else {
                it.copy(cameraPhotosDestinationResourceId = resourceId)
            }
        }
    }

    @Suppress("LongParameterList") // Mirrors the manager's host-supplied surface one-to-one.
    fun createResultManager(
        activity: FragmentActivity,
        lifecycleScope: CoroutineScope,
        sessionManager: CameraCaptureSessionManager,
        sendToMenuManager: SendToMenuManager,
        galleryThumbnail: ShapeableImageView,
        sendToButton: View,
        onError: (Int) -> Unit,
    ): CameraCaptureResultManager = CameraCaptureResultManager(
        activity = activity,
        lifecycleScope = lifecycleScope,
        applicationScope = applicationScope,
        sessionManager = sessionManager,
        settingsRepository = settingsRepository,
        saveCapturedMedia = saveCapturedMedia,
        saveFallbackNotifier = saveFallbackNotifier,
        ioDispatcher = ioDispatcher,
        sendToMenuManager = sendToMenuManager,
        galleryThumbnail = galleryThumbnail,
        sendToButton = sendToButton,
        onError = onError,
    )

    @Suppress("LongParameterList") // Mirrors the manager's host-supplied surface one-to-one.
    fun createSaveDestinationLabelManager(
        intent: Intent,
        flowManager: CameraCaptureFlowManager,
        rotationManager: CameraOverlayRotationManager,
        destinationLabel: OutlinedTextView,
        scenarioLabel: OutlinedTextView,
        lifecycleScope: CoroutineScope,
    ): CameraCaptureSaveDestinationLabelManager = CameraCaptureSaveDestinationLabelManager(
        intent = intent,
        flowManager = flowManager,
        saveCapturedMedia = saveCapturedMedia,
        rotationManager = rotationManager,
        destinationLabel = destinationLabel,
        scenarioLabel = scenarioLabel,
        lifecycleScope = lifecycleScope,
    )
}
