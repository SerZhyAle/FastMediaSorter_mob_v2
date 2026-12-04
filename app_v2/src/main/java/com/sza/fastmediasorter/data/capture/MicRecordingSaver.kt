package com.sza.fastmediasorter.data.capture

import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SaveFallbackReason
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.stats.CaptureKind
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single Activity-free backend for "save a finished microphone recording to its destination",
 * shared by the Browse mic flow, the home-screen Quick Audio Recorder widget (S0526) and the
 * main-menu quick voice note (S5194). Mirrors
 * [CameraCaptureSaver]: resolves the configured mic destination, then writes locally via the
 * collision-aware capture writer or uploads to a network resource.
 *
 * A destination that refuses the recording, by answering or by throwing, hands over to the recordings
 * folder and the recordings folder to Download; the result names the folder the clip landed in
 * (S0522, S5192, CAPTURE-OUTPUT rules 9 to 11). The caller owns the recorder lifecycle, the temp
 * file, and any user notification - this class returns the outcome.
 */
@Singleton
class MicRecordingSaver @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val resourceRepository: ResourceRepository,
    private val localCaptureDestinationWriter: LocalCaptureDestinationWriter,
    private val networkStateMonitor: NetworkStateMonitor,
    private val statsSink: StatsSink,
    private val fileOperationHandler: UnifiedFileOperationHandler,
) {

    /**
     * Outcome of a save. [fallbackReason] and [folderLabel] are non-null only when the recording was
     * redirected into the folder [folderLabel]; the caller turns them into a notice naming
     * [resourceName], which then is the destination that was missed: the configured resource (null
     * when it no longer exists), else the browsed one, else the recordings folder.
     * [savedName] is the name the file really got, which differs from the requested one when the
     * destination already held a file of that name.
     */
    data class Result(
        val success: Boolean,
        val savedPath: String?,
        val fallbackReason: SaveFallbackReason?,
        val resourceName: String?,
        val folderLabel: String?,
        val savedName: String? = null,
    )

    /**
     * A usable configured `micRecordingDestinationResourceId` wins; otherwise the browsed resource
     * when usable; otherwise the public default folders.
     *
     * @param browsedResource the resource currently browsed (Browse flow), or null (widget) so only
     *   the configured destination is considered.
     * @param upload invoked only for a network/cloud target; returns true on a successful transfer.
     *   Its `name` is free in the target folder and may differ from [name] by the ordinal.
     */
    suspend fun save(
        tempFile: File,
        name: String,
        browsedResource: MediaResource?,
        upload: suspend (tempFile: File, name: String, resource: MediaResource) -> Boolean,
    ): Result {
        val configuredId = settingsRepository.getSettings().first()
            .micRecordingDestinationResourceId
            ?.toLongOrNull()
        val configured = configuredId?.let { resourceRepository.getResourceById(it) }
        val chosen = configured?.takeIf { CaptureDestinationPolicy.isUsableTarget(it) }
        val target = chosen ?: browsedResource?.takeIf { CaptureDestinationPolicy.isUsableTarget(it) }
        val result = saveRescuingCancellation(tempFile, name, target?.name) {
            writeToTarget(tempFile, name, target, upload)
        }
        val choiceMissed = configuredId != null && chosen == null
        return if (choiceMissed) result.reportingMissedChoice(configured?.name, target) else result
    }

    /**
     * A configured destination that could not even be tried makes every successful save a redirect
     * (CAPTURE-OUTPUT rule 11), also when the stand-in took the clip at the first attempt.
     *
     * @param missedName null when the configured resource no longer exists.
     * @param standIn the browsed resource tried instead, or null when the default folders were.
     */
    private fun Result.reportingMissedChoice(missedName: String?, standIn: MediaResource?): Result {
        if (!success) return this
        val firstStop = standIn?.name ?: CaptureDestinationPolicy.defaultRecordingsDirectory().name
        return copy(
            fallbackReason = fallbackReason ?: SaveFallbackReason.ResourceUnavailable,
            resourceName = missedName,
            folderLabel = folderLabel ?: firstStop,
        )
    }

    /**
     * S0523 quick voice note: that entry never targets a resource, so neither the configured mic
     * destination nor a browsed one is read and the walk starts at the recordings folder. The caller
     * contract is the one of [save].
     */
    suspend fun saveToDefaultFolders(tempFile: File, name: String): Result =
        saveRescuingCancellation(tempFile, name, targetName = null) { writeToDefaultFolders(tempFile, name) }

    /** @param targetName the chosen resource, or null when the walk starts at the recordings folder. */
    private suspend fun saveRescuingCancellation(
        tempFile: File,
        name: String,
        targetName: String?,
        write: suspend () -> Saved?,
    ): Result {
        val saved = try {
            write()
        } catch (e: CancellationException) {
            // S3916: the host scope died mid-save (the network strategies swallow it, the local
            // write's withContext throws it). The temp file may be the only copy, so write it to the
            // default folders before propagating; the callers never reach their delete on this path.
            val rescued = withContext(NonCancellable) { writeToDefaultFolders(tempFile, name) }
            Timber.w("MicRecordingSaver: save cancelled name=%s rescuedTo=%s", name, rescued?.path)
            throw e
        }
        if (saved != null) statsSink.record(StatsEvent.Capture(CaptureKind.VOICE))
        val missedDefaultFolder = CaptureDestinationPolicy.defaultRecordingsDirectory().name
            .takeIf { saved?.fallbackReason != null }
        return Result(
            success = saved != null,
            savedPath = saved?.path,
            fallbackReason = saved?.fallbackReason,
            resourceName = targetName ?: missedDefaultFolder,
            folderLabel = saved?.folderLabel,
            savedName = saved?.name,
        )
    }

    /** Where the clip landed; [fallbackReason] and [folderLabel] are set together, for a redirect. */
    private data class Saved(
        val path: String,
        val name: String,
        val fallbackReason: SaveFallbackReason? = null,
        val folderLabel: String? = null,
    )

    /** The chosen destination first, then the default folders; null when nothing took the clip. */
    private suspend fun writeToTarget(
        tempFile: File,
        name: String,
        target: MediaResource?,
        upload: suspend (tempFile: File, name: String, resource: MediaResource) -> Boolean,
    ): Saved? = when {
        target == null -> writeToDefaultFolders(tempFile, name)
        target.type == ResourceType.LOCAL ->
            writeFolder(tempFile, target.path, name)?.let { Saved(it.location, it.displayName) }
                ?: writeToDefaultFolders(tempFile, name, SaveFallbackReason.ResourceWriteFailed)
        // Unreachable transport or failed upload - redirect locally so the clip survives.
        else -> uploadUnderFreeName(tempFile, name, target, upload)
            ?: writeToDefaultFolders(tempFile, name, SaveFallbackReason.ResourceUnavailable)
    }

    /**
     * CAPTURE-OUTPUT rules 5 and 6: the upload runs under a name the destination folder does not hold.
     * Null when nothing was sent; a folder that cannot be asked has refused the recording.
     */
    private suspend fun uploadUnderFreeName(
        tempFile: File,
        name: String,
        target: MediaResource,
        upload: suspend (tempFile: File, name: String, resource: MediaResource) -> Boolean,
    ): Saved? {
        if (!networkStateMonitor.canReach(target.type)) return null
        return fileOperationHandler.findFreeName(target.path, name).getOrNull()
            ?.takeIf { isUploaded(tempFile, it, target, upload) }
            ?.let { Saved(target.path.trimEnd('/') + '/' + it, it) }
    }

    /** A transfer backend that throws has refused the recording as much as one that answers false. */
    // Each backend raises its own exception types, and none of them may end the walk.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun isUploaded(
        tempFile: File,
        name: String,
        target: MediaResource,
        upload: suspend (tempFile: File, name: String, resource: MediaResource) -> Boolean,
    ): Boolean = try {
        upload(tempFile, name, target)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "MicRecordingSaver: upload threw for %s", name)
        false
    }

    /**
     * The recordings folder, then Download, its only fallback (CAPTURE-OUTPUT rule 9).
     *
     * @param redirect why these folders were not the first choice; null when they were.
     */
    private suspend fun writeToDefaultFolders(
        tempFile: File,
        name: String,
        redirect: SaveFallbackReason? = null,
    ): Saved? {
        val recordings = CaptureDestinationPolicy.defaultRecordingsDirectory()
        val inRecordings = writeToDevice(tempFile, recordings, name)
        return when {
            inRecordings == null ->
                writeToDevice(tempFile, CaptureDestinationPolicy.downloadsDirectory(), name)?.copy(
                    fallbackReason = redirect ?: SaveFallbackReason.ResourceWriteFailed,
                    folderLabel = CaptureDestinationPolicy.DOWNLOADS_FOLDER_LABEL,
                )
            redirect != null -> inRecordings.copy(fallbackReason = redirect, folderLabel = recordings.name)
            else -> inRecordings
        }
    }

    /**
     * Write [tempFile] into the public folder [dir] through the MediaStore-aware capture writer so the
     * collection is published correctly on API 29+ scoped storage. The returned path is the absolute
     * file path under the name the writer chose.
     */
    private suspend fun writeToDevice(tempFile: File, dir: File, name: String): Saved? =
        writeFolder(tempFile, dir.absolutePath, name)
            ?.let { Saved(File(dir, it.displayName).absolutePath, it.displayName) }

    /** One on-device folder's write; null means this folder said no and the next one must be tried. */
    // The media store and a document provider also refuse by throwing, each with its own types.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun writeFolder(
        tempFile: File,
        folder: String,
        name: String,
    ): LocalCaptureDestinationWriter.Saved? = try {
        localCaptureDestinationWriter.writeCapture(tempFile, folder, name)
            .onFailure { e -> Timber.e(e, "MicRecordingSaver: write failed for %s in %s", name, folder) }
            .getOrNull()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "MicRecordingSaver: write threw for %s in %s", name, folder)
        null
    }
}
