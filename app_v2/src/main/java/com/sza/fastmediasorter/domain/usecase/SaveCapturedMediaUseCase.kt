package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.capture.CameraCaptureSaver
import com.sza.fastmediasorter.data.capture.CameraCaptureTarget
import com.sza.fastmediasorter.data.capture.SaveResult
import com.sza.fastmediasorter.data.local.LocalMediaScanner
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.domain.model.CaptureSaveFallback
import com.sza.fastmediasorter.domain.model.CapturedMediaSave
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

/**
 * Single source of truth for persisting a freshly captured file from the camera entry points that
 * browse no folder: the main-menu "Camera", the camera launch widget and gestures, the headless
 * take-photo gesture and, with uploads off, the mirror (strategic S1924 6.1).
 *
 * The destination the user chose for this kind of capture wins (CAPTURE-OUTPUT rule 10), then the
 * camera folder, then Downloads (rule 9); a file that did not land in the first target says so
 * (rule 11). ADR-1 of S1924 forbids a second save backend beside [CameraCaptureSaver].
 */
class SaveCapturedMediaUseCase @Inject constructor(
    private val cameraCaptureSaver: CameraCaptureSaver,
    private val settingsRepository: SettingsRepository,
    private val resourceRepository: ResourceRepository,
    private val networkStateMonitor: NetworkStateMonitor,
    private val fileOperationHandler: UnifiedFileOperationHandler,
    private val refreshResourceFileCounts: dagger.Lazy<RefreshResourceFileCountsUseCase>,
) {

    /**
     * The saved file keeps [captured]'s own name, which the caller already allocated through
     * `CaptureFileNamer`.
     *
     * @param allowUpload false for a caller without a transfer backend; a network destination then
     *   counts as unavailable.
     * @param viewCopyDir where to keep a local copy of a capture sent to a network destination, so the
     *   caller can still show it; null when the caller shows nothing.
     */
    suspend operator fun invoke(
        captured: File,
        isVideo: Boolean,
        allowUpload: Boolean = true,
        viewCopyDir: File? = null,
    ): CapturedMediaSave {
        val choice = resolveChoice(isVideo, allowUpload)
        val inChosen = choice.target?.let { saveToChosen(captured, isVideo, it, viewCopyDir) }
        return inChosen ?: saveToCameraFolder(captured, choice)
    }

    /** Name of the target a capture of this kind is written to first, as the camera header shows it. */
    suspend fun firstTargetName(isVideo: Boolean): String =
        resolveChoice(isVideo, allowUpload = true).target?.name ?: CaptureDestinationPolicy.CAMERA_FOLDER_LABEL

    /** Null when nothing was written, so the camera folder still has to be tried. */
    private suspend fun saveToChosen(
        captured: File,
        isVideo: Boolean,
        target: CameraCaptureTarget.Resource,
        viewCopyDir: File?,
    ): CapturedMediaSave? {
        var viewCopy: String? = null
        val result = cameraCaptureSaver.save(
            captured,
            captured.name,
            target,
            keepTempOnFailure = true,
        ) { temp, name, resource ->
            upload(temp, name, resource, isVideo).also { sent ->
                if (sent) viewCopy = viewCopyDir?.let { keepViewCopy(temp, name, it) }
            }
        }
        if (result !is SaveResult.Success) {
            Timber.w("SaveCapturedMediaUseCase: chosen destination failed result=%s", result)
            return null
        }
        // A completed transfer reports the remote path, which this device cannot open as a file.
        val sentAway = target.type.isNetworkResource && result.fallbackReason == null
        refreshCountsAfterCapture(result.savedPath)
        return CapturedMediaSave(
            result = result,
            fallback = result.fallbackFolderLabel?.let { CaptureSaveFallback(it, target.name) },
            openableLocation = if (sentAway) viewCopy else result.savedPath,
        )
    }

    private suspend fun saveToCameraFolder(captured: File, choice: Choice): CapturedMediaSave {
        val result = cameraCaptureSaver.save(captured, captured.name, CameraCaptureTarget.CameraFolder) { _, _, _ ->
            false
        }
        if (result !is SaveResult.Success) return CapturedMediaSave(result)
        refreshCountsAfterCapture(result.savedPath)
        // The saver names a folder only when the camera folder itself refused; a missed choice is a
        // redirect even when the camera folder took the file.
        val redirectedTo = result.fallbackFolderLabel
            ?: CaptureDestinationPolicy.CAMERA_FOLDER_LABEL.takeIf { choice.userChose }
        return CapturedMediaSave(
            result = result,
            fallback = redirectedTo?.let { CaptureSaveFallback(it, choice.name) },
            openableLocation = result.savedPath,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun refreshCountsAfterCapture(savedPath: String) {
        withContext(NonCancellable) {
            runCatching {
                refreshResourceFileCounts.get().refreshLocalAndVirtualCounts(listOf(savedPath))
            }.onFailure { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "SaveCapturedMediaUseCase: post-capture count refresh failed")
            }
        }
    }

    private suspend fun resolveChoice(isVideo: Boolean, allowUpload: Boolean): Choice {
        val settings = settingsRepository.getSettings().first()
        val rawId = if (isVideo) {
            settings.videoRecordingDestinationResourceId
        } else {
            settings.cameraPhotosDestinationResourceId
        }
        val id = rawId?.toLongOrNull()
        val configured = id?.let { resourceRepository.getResourceById(it) }
        return when {
            // The virtual camera-photos entry names the camera folder itself, so it is no redirect.
            id == null || configured?.path == LocalMediaScanner.VIRTUAL_PATH_CAMERA_PHOTOS ->
                Choice(target = null, userChose = false, name = CaptureDestinationPolicy.CAMERA_FOLDER_LABEL)
            else -> Choice(
                target = configured?.takeIf { canTry(it, allowUpload) }?.toTarget(),
                userChose = true,
                name = configured?.name,
            )
        }
    }

    // A network destination without a suitable network is not tried at all: the attempt could only end
    // in a timeout before the same fallback.
    private fun canTry(resource: MediaResource, allowUpload: Boolean): Boolean {
        val reachable = when {
            resource.type == ResourceType.LOCAL -> true
            resource.type.isNetworkResource -> allowUpload && networkStateMonitor.canReach(resource.type)
            else -> false
        }
        return reachable && CaptureDestinationPolicy.isUsableTarget(resource)
    }

    private fun MediaResource.toTarget() = CameraCaptureTarget.Resource(
        id = id,
        name = name,
        path = path,
        type = type,
    )

    private suspend fun upload(
        tempFile: File,
        name: String,
        resource: CameraCaptureTarget.Resource,
        isVideo: Boolean,
    ): Boolean {
        val destination = MediaResource(
            id = resource.id,
            name = resource.name,
            path = resource.path,
            type = resource.type,
        )
        val source = MediaResource(
            id = NO_RESOURCE_ID,
            name = tempFile.parentFile?.name.orEmpty(),
            path = tempFile.parent.orEmpty(),
            type = ResourceType.LOCAL,
        )
        val file = MediaFile(
            name = name,
            path = tempFile.absolutePath,
            type = if (isVideo) MediaType.VIDEO else MediaType.IMAGE,
            size = tempFile.length(),
            createdDate = tempFile.lastModified(),
        )
        return fileOperationHandler.executeCopy(file, source, destination).isSuccess
    }

    /**
     * The saver deletes the scratch file after a transfer, so the copy is taken while it still exists.
     * Only the latest capture's copy is kept; dating it by the capture means a shot whose transfer
     * finishes late never evicts a newer one.
     */
    private fun keepViewCopy(tempFile: File, sentName: String, dir: File): String? {
        val copy = File(dir, sentName)
        return try {
            tempFile.copyTo(copy, overwrite = true)
            copy.setLastModified(tempFile.lastModified())
            dir.listFiles()?.filter { it.lastModified() < copy.lastModified() }?.forEach { it.delete() }
            copy.absolutePath
        } catch (e: IOException) {
            // The transfer already succeeded; only the on-screen follow-up is lost.
            Timber.w(e, "SaveCapturedMediaUseCase: view copy failed name=%s", tempFile.name)
            copy.delete()
            null
        }
    }

    /**
     * [target] is the chosen destination when it can be tried; [userChose] is true when something other
     * than the camera folder was asked for; [name] is what a redirect reports as unavailable, null when
     * the chosen folder no longer exists.
     */
    private data class Choice(
        val target: CameraCaptureTarget.Resource?,
        val userChose: Boolean,
        val name: String?,
    )

    private companion object {
        const val NO_RESOURCE_ID = -1L
    }
}
