package com.sza.fastmediasorter.util.image

import android.content.Context
import android.os.Environment
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.data.glide.AnimatedImageHeaderSniffer
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.util.ReplacementInterruptedException
import com.sza.fastmediasorter.utils.SafHelper
import java.io.File

/** Why an edit may not be written over its source (contract IMAGE-EDITOR rule 4). */
enum class ImageSaveBlock(@param:StringRes val reason: Int) {
    MISSING(R.string.image_save_missing),
    FORMAT_NOT_WRITABLE(R.string.image_save_copy_format),
    READ_ONLY(R.string.image_save_copy_read_only),
    MULTI_FRAME(R.string.image_save_copy_animated),
}

/** The message for a failed edit; an interrupted swap names the files that still hold the photo. */
fun Throwable.imageEditFailureText(context: Context, @StringRes fallback: Int): String =
    if (this is ReplacementInterruptedException) {
        context.getString(R.string.image_save_interrupted, survivors.joinToString("\n") { it.path })
    } else {
        context.getString(fallback)
    }

/** The toast for a copy an edit wrote: its name and folder, so the user can find a file the viewer does not show. */
fun Context.savedCopyText(savedPath: String): String {
    // A document copy is a content URI whose last segment is an encoded id, so split the readable form.
    val display = SafHelper.formatDisplayPath(savedPath)
    return getString(R.string.image_copy_saved, display.substringAfterLast('/'), display.substringBeforeLast('/', ""))
}

/** Decides, from the name and the header alone, where an image edit may be written. */
object ImageSavePlan {

    private const val LOSSY_COPY_EXTENSION = "jpg"
    private const val LOSSLESS_COPY_EXTENSION = "png"

    /** Formats `Bitmap.compress` can write. */
    private val WRITABLE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
    private val CAMERA_PHOTO_EXTENSIONS = setOf("heic", "heif")

    fun isWritable(fileName: String): Boolean = extensionOf(fileName) in WRITABLE_EXTENSIONS

    /** The reason [path] cannot be overwritten, or null when it can. A network path or a URI is judged by name only. */
    fun blockFor(path: String, canRequestWriteConsent: (String) -> Boolean = { false }): ImageSaveBlock? {
        val file = File(path)
        val isLocal = "://" !in path && !PathUtils.isNetworkPath(path)
        return when {
            isLocal && !file.exists() -> ImageSaveBlock.MISSING
            !isWritable(path) -> ImageSaveBlock.FORMAT_NOT_WRITABLE
            isLocal && !file.canWrite() && !canRequestWriteConsent(path) -> ImageSaveBlock.READ_ONLY
            isLocal && isMultiFrame(file) -> ImageSaveBlock.MULTI_FRAME
            else -> null
        }
    }

    /** Variant of [blockFor] that allows MediaStore write-consent requests for shared-storage files on API 30+. */
    fun blockFor(context: Context, path: String): ImageSaveBlock? =
        blockFor(path) { MediaStoreWriteConsent.findConsentUriIfNeeded(context, it) != null }

    /** The extension for an edited copy: the source's own when it can be written. */
    fun copyExtension(fileName: String): String = when (val extension = extensionOf(fileName)) {
        in WRITABLE_EXTENSIONS -> extension
        in CAMERA_PHOTO_EXTENSIONS -> LOSSY_COPY_EXTENSION
        else -> LOSSLESS_COPY_EXTENSION
    }

    /** [fileName] with an extension the app can write, so the bytes always match the name. */
    fun writableName(fileName: String): String =
        if (isWritable(fileName)) fileName else "${fileName.substringBeforeLast('.')}.${copyExtension(fileName)}"

    /** A free file called [name] beside [source], or in Downloads when that folder is read-only. */
    fun copyTarget(source: File, name: String): File {
        val folder = source.absoluteFile.parentFile?.takeIf { it.canWrite() }
            ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return File(folder, CaptureFileNamer.freeNameIn(folder, name))
    }

    private fun extensionOf(fileName: String): String =
        fileName.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    /** How many leading bytes [isMultiFrameHeader] needs to decide. */
    const val HEADER_PROBE_BYTES: Int = AnimatedImageHeaderSniffer.HEADER_PROBE_BYTES

    internal fun isMultiFrame(file: File): Boolean {
        val header = ByteArray(HEADER_PROBE_BYTES)
        val length = file.inputStream().use { it.read(header) }
        return isMultiFrameHeader(header, length)
    }

    /** True when the first [length] bytes of [header] open an animated (multi-frame) image. */
    fun isMultiFrameHeader(header: ByteArray, length: Int): Boolean =
        AnimatedImageHeaderSniffer.isAnimated(header, length)
}
