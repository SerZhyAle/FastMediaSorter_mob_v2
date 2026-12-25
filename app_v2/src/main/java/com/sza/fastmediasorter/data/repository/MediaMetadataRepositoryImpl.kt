package com.sza.fastmediasorter.data.repository

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.UnifiedFileCache
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.share.ShareableContent
import com.sza.fastmediasorter.core.util.AudioMetadataLoader
import com.sza.fastmediasorter.data.metadata.RemoteMetadataTransport
import com.sza.fastmediasorter.data.model.TrashMetadata
import com.sza.fastmediasorter.data.transfer.trash.TrashFolderContract
import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import com.sza.fastmediasorter.domain.model.AudioTagValues
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.MetadataBatchInspection
import com.sza.fastmediasorter.domain.model.MetadataEditBatchOutcome
import com.sza.fastmediasorter.domain.model.MetadataEditFailureReason
import com.sza.fastmediasorter.domain.model.MetadataEditItemOutcome
import com.sza.fastmediasorter.domain.model.MetadataEditTargetType
import com.sza.fastmediasorter.domain.model.MetadataReadOnlyReason
import com.sza.fastmediasorter.domain.model.MetadataSaveMode
import com.sza.fastmediasorter.domain.model.MetadataSaveOptions
import com.sza.fastmediasorter.domain.model.PhotoMetadataEditSpec
import com.sza.fastmediasorter.domain.model.PhotoMetadataSummary
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.WritableMetadataDestination
import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.domain.repository.MediaMetadataRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.util.audio.AudioTagEditor
import com.sza.fastmediasorter.util.audio.UnsupportedAudioTagFormatException
import com.sza.fastmediasorter.util.image.PhotoMetadataEditor
import com.sza.fastmediasorter.util.image.UnsupportedPhotoMetadataFormatException
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class MediaMetadataRepositoryImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val remoteTransport: RemoteMetadataTransport,
    private val unifiedFileCache: UnifiedFileCache,
    private val audioMetadataLoader: AudioMetadataLoader,
    private val audioMetadataCacheRepository: AudioMetadataCacheRepository,
    private val resourceRepository: ResourceRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : MediaMetadataRepository {

    private companion object {
        const val CLEAN_SHARE_DIR = "clean_share_temp"
        const val STAGE_DIR = "metadata_edit_stage"
        const val CLEAN_SHARE_MAX_AGE_MS = 60L * 60L * 1000L
        const val COPY_SUFFIX = "_clean"
    }

    override suspend fun inspectBatch(
        files: List<MediaFile>,
        isResourceReadOnly: Boolean,
    ): MetadataBatchInspection = withContext(ioDispatcher) {
        val photos = files.filter { it.type == MediaType.IMAGE }
        val audios = files.filter { it.type == MediaType.AUDIO }
        when {
            photos.isNotEmpty() -> inspectPhotoBatch(files, photos, isResourceReadOnly)
            audios.isNotEmpty() -> inspectAudioBatch(files, audios, isResourceReadOnly)
            else -> MetadataBatchInspection(
                targetType = MetadataEditTargetType.UNSUPPORTED,
                totalSelected = files.size,
                eligibleCount = 0,
                skippedCount = files.size,
                writableCount = 0,
                readOnlyCount = 0,
                unsupportedFormatCount = files.size,
                locationCount = 0,
                cameraInfoCount = 0,
                dateTimeCount = 0,
                descriptionCount = 0,
                anyRemovableCount = 0,
                isReadOnlySource = isResourceReadOnly,
                readOnlyReason = if (isResourceReadOnly) {
                    MetadataReadOnlyReason.READ_ONLY_SOURCE
                } else {
                    MetadataReadOnlyReason.NONE
                },
            )
        }
    }

    private suspend fun inspectPhotoBatch(
        allFiles: List<MediaFile>,
        photos: List<MediaFile>,
        isResourceReadOnly: Boolean,
    ): MetadataBatchInspection {
        val stageDir = stagingSubDir("inspect")
        var writableCount = 0
        var readOnlyCount = 0
        var unsupportedCount = 0
        var locationCount = 0
        var cameraCount = 0
        var dateCount = 0
        var descCount = 0
        var removableCount = 0
        var singleSummary: PhotoMetadataSummary? = null
        val itemReasons = mutableListOf<MetadataReadOnlyReason>()

        try {
            for (mediaFile in photos) {
                val reason = itemReadOnlyReason(mediaFile, isResourceReadOnly)
                itemReasons.add(reason)
                val readOnly = reason != MetadataReadOnlyReason.NONE
                if (readOnly) readOnlyCount++
                val writableFmt = PhotoMetadataEditor.isWritableFormat(mediaFile.name)
                if (!writableFmt) {
                    unsupportedCount++
                } else if (!readOnly) {
                    writableCount++
                }
                val summary = inspectSinglePhoto(mediaFile, stageDir)
                if (photos.size == 1) singleSummary = summary
                if (summary.hasLocation) locationCount++
                if (summary.hasCameraInfo || summary.hasSoftwareInfo) cameraCount++
                if (summary.hasDateTime) dateCount++
                if (summary.hasDescription) descCount++
                if (summary.hasAnyRemovable) removableCount++
            }
        } finally {
            stageDir.deleteRecursively()
        }

        return MetadataBatchInspection(
            targetType = MetadataEditTargetType.PHOTO,
            totalSelected = allFiles.size,
            eligibleCount = photos.size,
            skippedCount = allFiles.size - photos.size,
            writableCount = writableCount,
            readOnlyCount = readOnlyCount,
            unsupportedFormatCount = unsupportedCount,
            locationCount = locationCount,
            cameraInfoCount = cameraCount,
            dateTimeCount = dateCount,
            descriptionCount = descCount,
            anyRemovableCount = removableCount,
            singlePhotoDateTimeMillis = singleSummary?.dateTimeOriginalMillis,
            singlePhotoDescription = singleSummary?.description,
            isReadOnlySource = isResourceReadOnly || readOnlyCount == photos.size,
            readOnlyReason = MediaMetadataReadOnlyClassifier.summarizeBatch(
                isResourceReadOnly,
                photos.size,
                itemReasons,
            ),
        )
    }

    private suspend fun inspectAudioBatch(
        allFiles: List<MediaFile>,
        audios: List<MediaFile>,
        isResourceReadOnly: Boolean,
    ): MetadataBatchInspection {
        val stageDir = stagingSubDir("inspect_audio")
        var writableCount = 0
        var readOnlyCount = 0
        var unsupportedCount = 0
        var firstValues: AudioTagValues? = null
        val itemReasons = mutableListOf<MetadataReadOnlyReason>()

        try {
            for (mediaFile in audios) {
                val reason = itemReadOnlyReason(mediaFile, isResourceReadOnly)
                itemReasons.add(reason)
                val readOnly = reason != MetadataReadOnlyReason.NONE
                if (readOnly) readOnlyCount++
                val writableFmt = AudioTagEditor.isWritableFormat(mediaFile.name)
                if (!writableFmt) {
                    unsupportedCount++
                } else if (!readOnly) {
                    writableCount++
                }
                val values = inspectSingleAudio(mediaFile, stageDir)
                if (firstValues == null) firstValues = values
            }
        } finally {
            stageDir.deleteRecursively()
        }

        val fallback = audios.first()
        return MetadataBatchInspection(
            targetType = MetadataEditTargetType.AUDIO,
            totalSelected = allFiles.size,
            eligibleCount = audios.size,
            skippedCount = allFiles.size - audios.size,
            writableCount = writableCount,
            readOnlyCount = readOnlyCount,
            unsupportedFormatCount = unsupportedCount,
            locationCount = 0,
            cameraInfoCount = 0,
            dateTimeCount = 0,
            descriptionCount = 0,
            anyRemovableCount = 0,
            audioArtist = firstValues?.artist ?: fallback.artist,
            audioTitle = if (audios.size == 1) (firstValues?.title ?: fallback.title) else null,
            audioAlbum = firstValues?.album ?: fallback.album,
            isReadOnlySource = isResourceReadOnly || readOnlyCount == audios.size,
            readOnlyReason = MediaMetadataReadOnlyClassifier.summarizeBatch(
                isResourceReadOnly,
                audios.size,
                itemReasons,
            ),
        )
    }

    private suspend fun inspectSinglePhoto(mediaFile: MediaFile, stageDir: File): PhotoMetadataSummary {
        val localFile = File(mediaFile.path)
        return if (!remoteTransport.isNetworkPath(mediaFile.path) &&
            !remoteTransport.isCloudPath(mediaFile.path) &&
            !remoteTransport.isContentUri(mediaFile.path)
        ) {
            PhotoMetadataEditor.inspect(localFile)
        } else {
            val staged = remoteTransport.downloadToTemp(mediaFile, stageDir)
            if (staged != null) PhotoMetadataEditor.inspect(staged) else PhotoMetadataSummary()
        }
    }

    private suspend fun inspectSingleAudio(mediaFile: MediaFile, stageDir: File): AudioTagValues {
        val localFile = File(mediaFile.path)
        return if (!remoteTransport.isNetworkPath(mediaFile.path) &&
            !remoteTransport.isCloudPath(mediaFile.path) &&
            !remoteTransport.isContentUri(mediaFile.path)
        ) {
            AudioTagEditor.read(localFile)
        } else {
            val staged = remoteTransport.downloadToTemp(mediaFile, stageDir)
            if (staged != null) AudioTagEditor.read(staged) else AudioTagValues()
        }
    }

    override suspend fun applyPhotoEdit(
        files: List<MediaFile>,
        spec: PhotoMetadataEditSpec,
        options: MetadataSaveOptions,
    ): MetadataEditBatchOutcome = withContext(ioDispatcher) {
        val photos = files.filter { it.type == MediaType.IMAGE }
        val skipped = files.size - photos.size
        executeBatch(photos, skipped, options) { file, stageDir ->
            processSingleItem(file, options, stageDir) { src, dst ->
                PhotoMetadataEditor.apply(src, dst, spec, stageDir)
            }
        }
    }

    override suspend fun applyAudioTags(
        files: List<MediaFile>,
        spec: AudioTagEditSpec,
        options: MetadataSaveOptions,
    ): MetadataEditBatchOutcome = withContext(ioDispatcher) {
        val audios = files.filter { it.type == MediaType.AUDIO }
        val skipped = files.size - audios.size
        executeBatch(audios, skipped, options) { file, stageDir ->
            val effectiveSpec = if (audios.size > 1) spec.copy(updateTitle = false) else spec
            val outcome = processSingleItem(file, options, stageDir) { src, dst ->
                AudioTagEditor.write(src, dst, effectiveSpec, stageDir)
            }
            if (outcome.success) {
                audioMetadataLoader.invalidate(file.path, file.resourceId)
                audioMetadataCacheRepository.invalidateMetadata(file.name)
            }
            outcome
        }
    }

    private suspend fun executeBatch(
        items: List<MediaFile>,
        skipped: Int,
        options: MetadataSaveOptions,
        processor: suspend (MediaFile, File) -> MetadataEditItemOutcome,
    ): MetadataEditBatchOutcome {
        val stageDir = stagingSubDir("batch")
        val outcomes = mutableListOf<MetadataEditItemOutcome>()
        try {
            for (item in items) {
                val itemOutcome = try {
                    processor(item, stageDir)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    Timber.w(e, "MediaMetadataRepository: I/O error on %s", item.path)
                    MetadataEditItemOutcome(
                        sourcePath = item.path,
                        success = false,
                        failureReason = MetadataEditFailureReason.IO_ERROR,
                    )
                } catch (e: SecurityException) {
                    Timber.w(e, "MediaMetadataRepository: permission error on %s", item.path)
                    MetadataEditItemOutcome(
                        sourcePath = item.path,
                        success = false,
                        failureReason = MetadataEditFailureReason.READ_ONLY,
                    )
                } catch (e: IllegalStateException) {
                    Timber.w(e, "MediaMetadataRepository: illegal state on %s", item.path)
                    MetadataEditItemOutcome(
                        sourcePath = item.path,
                        success = false,
                        failureReason = MetadataEditFailureReason.IO_ERROR,
                    )
                } catch (e: IllegalArgumentException) {
                    Timber.w(e, "MediaMetadataRepository: invalid argument on %s", item.path)
                    MetadataEditItemOutcome(
                        sourcePath = item.path,
                        success = false,
                        failureReason = MetadataEditFailureReason.UNSUPPORTED_FORMAT,
                    )
                }
                outcomes.add(itemOutcome)
            }
        } finally {
            stageDir.deleteRecursively()
        }
        val succeeded = outcomes.count { it.success }
        val failed = outcomes.count { !it.success }
        val trashedCount = outcomes.count { it.trashedOriginal }
        val savedCopyPaths = if (options.saveMode != MetadataSaveMode.IN_PLACE_WITH_TRASH) {
            outcomes.mapNotNull { if (it.success) it.outputPath else null }
        } else {
            emptyList()
        }
        val primaryFailure = outcomes.firstOrNull { !it.success }?.failureReason
        return MetadataEditBatchOutcome(
            succeeded = succeeded,
            failed = failed,
            skipped = skipped,
            trashedCount = trashedCount,
            savedCopyPaths = savedCopyPaths,
            primaryFailure = primaryFailure,
            items = outcomes,
        )
    }

    private suspend fun processSingleItem(
        file: MediaFile,
        options: MetadataSaveOptions,
        stageDir: File,
        transform: (File, File) -> Result<Unit>,
    ): MetadataEditItemOutcome {
        val path = file.path
        val isRemoteOrSaf = remoteTransport.isNetworkPath(path) ||
            remoteTransport.isCloudPath(path) ||
            remoteTransport.isContentUri(path)
        return if (!isRemoteOrSaf) {
            processLocalItem(file, options, transform)
        } else {
            processRemoteOrSafItem(file, options, stageDir, transform)
        }
    }

    private fun processLocalItem(
        file: MediaFile,
        options: MetadataSaveOptions,
        transform: (File, File) -> Result<Unit>,
    ): MetadataEditItemOutcome {
        val sourceFile = File(file.path)
        val writeBlocked = options.saveMode != MetadataSaveMode.SAVE_COPY_TO_FOLDER &&
            isItemReadOnly(file, options.isResourceReadOnly)
        val targetFile = if (writeBlocked) null else resolveLocalTarget(sourceFile, options)
        return if (targetFile == null) {
            failureOutcome(file.path, MetadataEditFailureReason.READ_ONLY)
        } else {
            var trashed = false
            if (options.saveMode == MetadataSaveMode.IN_PLACE_WITH_TRASH && options.useTrash) {
                trashed = backupLocalOriginalToTrash(sourceFile, file)
            }
            val result = transform(sourceFile, targetFile)
            if (result.isSuccess) {
                MediaStoreNotifier.notifyFile(context, targetFile.absolutePath, "modification")
                MetadataEditItemOutcome(
                    sourcePath = file.path,
                    outputPath = targetFile.absolutePath,
                    success = true,
                    trashedOriginal = trashed,
                )
            } else {
                failureOutcome(file.path, classifyFailure(result.exceptionOrNull()))
            }
        }
    }

    private fun resolveLocalTarget(sourceFile: File, options: MetadataSaveOptions): File? = when (options.saveMode) {
        MetadataSaveMode.IN_PLACE_WITH_TRASH -> sourceFile
        MetadataSaveMode.SAVE_AS_COPY -> {
            val parent = sourceFile.absoluteFile.parentFile ?: return null
            val copyName = freeCopyName(parent, sourceFile.name)
            File(parent, copyName)
        }
        MetadataSaveMode.SAVE_COPY_TO_FOLDER -> {
            val dirPath = options.destinationDirPath ?: return null
            val dir = File(dirPath)
            if (!dir.exists()) dir.mkdirs()
            if (!dir.canWrite()) return null
            val copyName = freeCopyName(dir, sourceFile.name)
            File(dir, copyName)
        }
    }

    private fun backupLocalOriginalToTrash(sourceFile: File, mediaFile: MediaFile): Boolean {
        val parentPath = sourceFile.absoluteFile.parent
        val timestamp = System.currentTimeMillis()
        val snapshotDir = parentPath?.let { File(TrashFolderContract.buildSnapshotPath(it, timestamp)) }
        val ready = snapshotDir != null && (snapshotDir.exists() || snapshotDir.mkdirs())
        return if (!ready) {
            false
        } else {
            try {
                val backupFile = File(snapshotDir, sourceFile.name)
                sourceFile.copyTo(backupFile, overwrite = true)
                val meta = TrashMetadata(
                    originalPath = sourceFile.absolutePath,
                    resourceId = mediaFile.resourceId ?: 0L,
                    resourceType = ResourceType.LOCAL.name,
                    deletedFiles = listOf(sourceFile.name),
                    deletionTimestamp = timestamp,
                )
                File(snapshotDir, "metadata.json").writeText(meta.toJson())
                true
            } catch (e: IOException) {
                Timber.w(e, "MediaMetadataRepository: local trash backup failed for %s", sourceFile.name)
                false
            }
        }
    }

    private suspend fun processRemoteOrSafItem(
        file: MediaFile,
        options: MetadataSaveOptions,
        stageDir: File,
        transform: (File, File) -> Result<Unit>,
    ): MetadataEditItemOutcome {
        val path = file.path
        val readOnlyBlocked = options.saveMode != MetadataSaveMode.SAVE_COPY_TO_FOLDER &&
            (options.isResourceReadOnly || remoteTransport.isCloudPath(path))
        val stagedSource = if (readOnlyBlocked) null else remoteTransport.downloadToTemp(file, stageDir)
        return when {
            readOnlyBlocked -> failureOutcome(path, MetadataEditFailureReason.READ_ONLY)
            stagedSource == null -> failureOutcome(path, MetadataEditFailureReason.IO_ERROR)
            else -> {
                val editedOut = File(stageDir, "out_${UUID.randomUUID()}_${stagedSource.name}")
                val result = transform(stagedSource, editedOut)
                if (result.isFailure) {
                    editedOut.delete()
                    failureOutcome(path, classifyFailure(result.exceptionOrNull()))
                } else {
                    commitRemoteOrSafResult(file, stagedSource, editedOut, options)
                }
            }
        }
    }

    private suspend fun commitRemoteOrSafResult(
        file: MediaFile,
        stagedSource: File,
        editedOut: File,
        options: MetadataSaveOptions,
    ): MetadataEditItemOutcome {
        val path = file.path
        return try {
            when (options.saveMode) {
                MetadataSaveMode.SAVE_COPY_TO_FOLDER -> {
                    val dirPath = options.destinationDirPath ?: return failureOutcome(
                        path,
                        MetadataEditFailureReason.READ_ONLY,
                    )
                    val destDir = File(dirPath)
                    if (!destDir.exists()) destDir.mkdirs()
                    val target = File(destDir, freeCopyName(destDir, file.name))
                    editedOut.copyTo(target, overwrite = true)
                    MediaStoreNotifier.notifyFile(context, target.absolutePath, "modification")
                    MetadataEditItemOutcome(sourcePath = path, outputPath = target.absolutePath, success = true)
                }
                MetadataSaveMode.SAVE_AS_COPY -> commitRemoteSaveAsCopy(path, editedOut, file.name)
                MetadataSaveMode.IN_PLACE_WITH_TRASH -> commitRemoteInPlace(file, stagedSource, editedOut, options)
            }
        } finally {
            editedOut.delete()
        }
    }

    private suspend fun commitRemoteSaveAsCopy(
        path: String,
        editedOut: File,
        originalName: String,
    ): MetadataEditItemOutcome {
        val copyName = withCopySuffix(originalName)
        return if (remoteTransport.isContentUri(path)) {
            val createdUri = remoteTransport.placeCopyBesideSaf(path, editedOut, copyName)
            if (createdUri != null) {
                MetadataEditItemOutcome(sourcePath = path, outputPath = createdUri, success = true)
            } else {
                failureOutcome(path, MetadataEditFailureReason.IO_ERROR)
            }
        } else {
            val namedCopy = File(editedOut.parentFile, copyName)
            editedOut.copyTo(namedCopy, overwrite = true)
            val uploaded = remoteTransport.uploadToNetwork(namedCopy, path, overwrite = false)
            namedCopy.delete()
            if (uploaded) {
                val remoteCopyPath = "${path.substringBeforeLast('/')}/$copyName"
                MetadataEditItemOutcome(sourcePath = path, outputPath = remoteCopyPath, success = true)
            } else {
                failureOutcome(path, MetadataEditFailureReason.IO_ERROR)
            }
        }
    }

    private suspend fun commitRemoteInPlace(
        file: MediaFile,
        stagedSource: File,
        editedOut: File,
        options: MetadataSaveOptions,
    ): MetadataEditItemOutcome {
        val path = file.path
        val timestamp = System.currentTimeMillis()
        var trashed = false
        return if (remoteTransport.isContentUri(path)) {
            if (options.useTrash) {
                trashed = remoteTransport.backupSafToTrash(path, timestamp)
            }
            if (remoteTransport.overwriteSaf(path, editedOut)) {
                MetadataEditItemOutcome(sourcePath = path, outputPath = path, success = true, trashedOriginal = trashed)
            } else {
                failureOutcome(path, MetadataEditFailureReason.IO_ERROR)
            }
        } else {
            if (options.useTrash) {
                trashed = remoteTransport.backupNetworkToTrash(stagedSource, path, timestamp)
            }
            val uploaded = remoteTransport.uploadToNetwork(editedOut, path, overwrite = true)
            if (uploaded) {
                unifiedFileCache.getCachedFile(path, file.size)?.delete()
                MetadataEditItemOutcome(sourcePath = path, outputPath = path, success = true, trashedOriginal = trashed)
            } else {
                failureOutcome(path, MetadataEditFailureReason.IO_ERROR)
            }
        }
    }

    override suspend fun prepareCleanShareCopy(content: ShareableContent): Result<ShareableContent> =
        withContext(ioDispatcher) {
            val cleanRoot = File(context.cacheDir, CLEAN_SHARE_DIR)
            if (!cleanRoot.exists()) cleanRoot.mkdirs()
            pruneExpiredCleanShareFiles(cleanRoot)

            val stageDir = stagingSubDir("clean_share")
            try {
                val cleanedUris = mutableListOf<Uri>()
                for ((index, uri) in content.uris.withIndex()) {
                    val mime = context.contentResolver.getType(uri) ?: content.mime
                    val ext = extensionForMimeOrUri(mime, uri)
                    if (ext != null && PhotoMetadataEditor.isWritableFormat("file.$ext")) {
                        val rawTemp = File(stageDir, "src_${index}_${UUID.randomUUID()}.$ext")
                        val cleanTemp = File(cleanRoot, "clean_${System.currentTimeMillis()}_$index.$ext")
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            rawTemp.outputStream().use { out -> input.copyTo(out) }
                        } ?: throw IOException("Cannot read share URI: $uri")
                        val applyRes = PhotoMetadataEditor.apply(
                            sourceFile = rawTemp,
                            targetFile = cleanTemp,
                            spec = PhotoMetadataEditSpec.CLEAN_SHARE,
                            stageDir = stageDir,
                        )
                        if (applyRes.isFailure) {
                            throw applyRes.exceptionOrNull() ?: IOException("Failed to strip metadata")
                        }
                        cleanedUris.add(
                            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", cleanTemp),
                        )
                    } else {
                        cleanedUris.add(uri)
                    }
                }
                Result.success(content.copy(uris = cleanedUris))
            } catch (e: IOException) {
                Timber.w(e, "MediaMetadataRepository: clean share failed")
                Result.failure(e)
            } catch (e: SecurityException) {
                Timber.w(e, "MediaMetadataRepository: clean share permission error")
                Result.failure(e)
            } catch (e: IllegalArgumentException) {
                Timber.w(e, "MediaMetadataRepository: clean share invalid format")
                Result.failure(e)
            } finally {
                stageDir.deleteRecursively()
            }
        }

    override suspend fun listWritableDestinationFolders(): List<WritableMetadataDestination> =
        withContext(ioDispatcher) {
            val result = mutableListOf<WritableMetadataDestination>()
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (downloads != null && downloads.exists() && downloads.canWrite()) {
                result.add(
                    WritableMetadataDestination(
                        name = context.getString(R.string.resource_name_downloads),
                        path = downloads.absolutePath,
                    ),
                )
            }
            val resources = resourceRepository.getAllResourcesSync()
            for (res in resources) {
                if (res.type == ResourceType.LOCAL && res.allowsWriteOperations()) {
                    val dir = File(res.path)
                    if (dir.isDirectory && dir.canWrite() && result.none { it.path == dir.absolutePath }) {
                        result.add(WritableMetadataDestination(name = res.name, path = dir.absolutePath))
                    }
                }
            }
            result
        }

    private fun pruneExpiredCleanShareFiles(cleanRoot: File) {
        val cutoff = System.currentTimeMillis() - CLEAN_SHARE_MAX_AGE_MS
        cleanRoot.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }

    private fun extensionForMimeOrUri(mime: String?, uri: Uri): String? {
        val normalizedMime = mime?.lowercase().orEmpty()
        return when {
            normalizedMime == "image/jpeg" || normalizedMime == "image/jpg" -> "jpg"
            normalizedMime == "image/png" -> "png"
            normalizedMime == "image/webp" -> "webp"
            else -> {
                val tail = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
                tail?.takeIf { PhotoMetadataEditor.isWritableFormat("f.$it") }
            }
        }
    }

    private fun isItemReadOnly(file: MediaFile, isResourceReadOnly: Boolean): Boolean =
        itemReadOnlyReason(file, isResourceReadOnly) != MetadataReadOnlyReason.NONE

    private fun itemReadOnlyReason(file: MediaFile, isResourceReadOnly: Boolean): MetadataReadOnlyReason =
        MediaMetadataReadOnlyClassifier.classifyItem(context, remoteTransport, file, isResourceReadOnly)

    private fun classifyFailure(error: Throwable?): MetadataEditFailureReason = when (error) {
        is UnsupportedPhotoMetadataFormatException, is UnsupportedAudioTagFormatException ->
            MetadataEditFailureReason.UNSUPPORTED_FORMAT
        is SecurityException -> MetadataEditFailureReason.READ_ONLY
        else -> MetadataEditFailureReason.IO_ERROR
    }

    private fun failureOutcome(path: String, reason: MetadataEditFailureReason): MetadataEditItemOutcome =
        MetadataEditItemOutcome(sourcePath = path, success = false, failureReason = reason)

    private fun freeCopyName(dir: File, originalName: String): String =
        CaptureFileNamer.freeNameIn(dir, withCopySuffix(originalName))

    private fun withCopySuffix(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) {
            "${fileName.substring(0, dot)}$COPY_SUFFIX${fileName.substring(dot)}"
        } else {
            "$fileName$COPY_SUFFIX"
        }
    }

    private fun stagingSubDir(prefix: String): File =
        File(File(context.cacheDir, STAGE_DIR), "${prefix}_${UUID.randomUUID()}").apply { mkdirs() }
}
