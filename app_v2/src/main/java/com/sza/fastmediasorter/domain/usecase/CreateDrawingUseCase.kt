package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry
import com.sza.fastmediasorter.data.local.staging.StagedKind
import com.sza.fastmediasorter.data.local.staging.StagingDirectoryProvider
import com.sza.fastmediasorter.domain.files.FileNameConflictResolver
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.util.DrawingTargetPolicy
import com.sza.fastmediasorter.util.ExifTimeWriter
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

/**
 * Creates the initial blank JPEG file for the S0191 Browse -> Draw flow.
 *
 * Unlike text notes, the drawing editor needs real image bytes immediately so PlayerActivity
 * can display the file and enter draw mode on top of it. LOCAL resources therefore get a real
 * file in the target folder up front; network/cloud resources get a staged local JPEG that will
 * later be committed to the remote parent on Save.
 */
class CreateDrawingUseCase @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val stagingDirectoryProvider: StagingDirectoryProvider,
    private val stagingRegistry: LocalStagingRegistry,
) {

    private val forbiddenChars = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    /** [capturedAtMillis] is the instant [fileName] was formed from. */
    suspend operator fun invoke(
        resource: MediaResource,
        parentPath: String,
        fileName: String,
        capturedAtMillis: Long,
    ): Result<String> = withContext(Dispatchers.IO) {
        // S2625: the user flag alone misses the probe for LOCAL/CLOUD and never refuses a stream.
        if (!resource.allowsWriteOperations()) {
            return@withContext Result.failure(Exception("Resource does not allow write operations"))
        }

        val trimmedName = fileName.trim()
        if (trimmedName.isEmpty()) {
            return@withContext Result.failure(Exception("File name cannot be empty"))
        }

        if (trimmedName.any { it in forbiddenChars }) {
            return@withContext Result.failure(Exception("File name contains invalid characters"))
        }

        if (trimmedName.length > 255) {
            return@withContext Result.failure(Exception("File name is too long"))
        }

        val requestedName = ensureJpegExtension(trimmedName)
        val initialBytes = buildBlankDrawingBytes()

        val resolvedParentPath = DrawingTargetPolicy.resolveParentPath(resource, parentPath)
        DrawingTargetPolicy.ensureFallbackDirectoryIfNeeded(resource, resolvedParentPath)
            .onFailure { return@withContext Result.failure(it) }

        runCatching {
            when (resource.type) {
                ResourceType.LOCAL -> createLocalDrawing(
                    resource = resource,
                    parentPath = resolvedParentPath,
                    requestedName = requestedName,
                    bytes = initialBytes,
                    capturedAtMillis = capturedAtMillis,
                )

                else -> createStagedDrawing(
                    resource = resource,
                    parentPath = resolvedParentPath,
                    requestedName = requestedName,
                    bytes = initialBytes,
                    capturedAtMillis = capturedAtMillis,
                )
            }.absolutePath
        }
    }

    private fun createLocalDrawing(
        resource: MediaResource,
        parentPath: String,
        requestedName: String,
        bytes: ByteArray,
        capturedAtMillis: Long,
    ): File {
        val parentDir = File(parentPath)
        require(parentDir.exists() && parentDir.isDirectory) {
            "Target parent directory is unavailable: $parentPath"
        }

        val (finalName, _) = FileNameConflictResolver.resolveLocal(parentDir, requestedName)
        val targetFile = File(parentDir, finalName)
        writeBlankDrawing(targetFile, bytes, capturedAtMillis)

        stagingRegistry.register(
            file = targetFile,
            targetResourceId = resource.id,
            targetParentPath = parentPath,
            intendedName = finalName,
            kind = StagedKind.DRAWING,
            location = LocalStagingRegistry.Location.LOCAL_DEFERRED,
        )

        // Register the new JPEG in MediaStore so it surfaces in the "all images" / "camera"
        // aggregate views, not only in the direct folder listing.
        MediaStoreNotifier.notifyFile(appContext, targetFile.absolutePath, "create-drawing")

        return targetFile
    }

    private fun createStagedDrawing(
        resource: MediaResource,
        parentPath: String,
        requestedName: String,
        bytes: ByteArray,
        capturedAtMillis: Long,
    ): File {
        val stagingDir = stagingDirectoryProvider.directoryFor(StagedKind.DRAWING)
        val suffix = requestedName.substringAfterLast('.', "jpg").let { ".${it.lowercase()}" }
        val stagingFile = File.createTempFile("drawing_", suffix, stagingDir)
        writeBlankDrawing(stagingFile, bytes, capturedAtMillis)

        stagingRegistry.register(
            file = stagingFile,
            targetResourceId = resource.id,
            targetParentPath = parentPath,
            intendedName = requestedName,
            kind = StagedKind.DRAWING,
            location = LocalStagingRegistry.Location.NETWORK_STAGED,
        )

        return stagingFile
    }

    // CAPTURE-OUTPUT rule 16: the file dates itself with the second in its name. A failed tag write is
    // logged by the writer and keeps the drawing, which the name still dates.
    private fun writeBlankDrawing(file: File, bytes: ByteArray, capturedAtMillis: Long) {
        file.writeBytes(bytes)
        ExifTimeWriter.writeCaptureTime(file, capturedAtMillis)
    }

    private fun ensureJpegExtension(name: String): String {
        // A bare trailing dot ("foo.") has no real extension - detect via substringAfterLast, not
        // contains('.'), then strip the dangling dot before appending (mirrors ImageEditorFileNamer).
        val hasExtension = name.substringAfterLast('.', "").isNotBlank()
        return if (hasExtension) name else "${name.trimEnd('.')}.jpg"
    }

    private fun buildBlankDrawingBytes(): ByteArray {
        val metrics = appContext.resources.displayMetrics
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val backgroundColor = resolveBackgroundColor()

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bitmap).drawColor(backgroundColor)
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) {
                    "Failed to encode the blank drawing bitmap"
                }
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun resolveBackgroundColor(): Int {
        val nightMask = appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return if (nightMask == Configuration.UI_MODE_NIGHT_YES) Color.BLACK else Color.WHITE
    }
}
