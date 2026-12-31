package com.sza.fastmediasorter.ui.player.helpers

import android.content.ContentResolver
import android.net.Uri
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.util.image.ImageSaveBlock
import com.sza.fastmediasorter.util.image.ImageSavePlan
import java.io.FileNotFoundException

/**
 * Decides up front whether the draw editor may overwrite a file in place (contract IMAGE-EDITOR 0.1 rule 4).
 *
 * Local paths go straight through [ImageSavePlan.blockFor]. Content URIs often omit a file extension in the URI
 * itself (e.g. MediaStore IDs), so format writability is checked from [displayName] and multi-frame / missing
 * checks read only header bytes via [openContentHeader]. Remote paths that the draw editor cannot overwrite in
 * place report [ImageSaveBlock.FORMAT_NOT_WRITABLE] or [ImageSaveBlock.READ_ONLY].
 */
internal object DrawSaveReplaceability {

    fun blockFor(
        path: String,
        displayName: String,
        isResourceReadOnly: Boolean = false,
        isStagedNewDrawing: Boolean = false,
        openContentHeader: ((String) -> ContentHeaderProbe)? = null,
        canRequestWriteConsent: (String) -> Boolean = { false },
    ): ImageSaveBlock? {
        if (isStagedNewDrawing) return null
        val normalized = path.removePrefix("file://")
        val isLocal = "://" !in normalized && !PathUtils.isNetworkPath(normalized)
        return when {
            isLocal -> {
                ImageSavePlan.blockFor(normalized, canRequestWriteConsent)
                    ?: ImageSaveBlock.READ_ONLY.takeIf { isResourceReadOnly }
            }
            normalized.startsWith("content://") -> blockForContentUri(
                uri = normalized,
                displayName = displayName,
                isResourceReadOnly = isResourceReadOnly,
                openContentHeader = openContentHeader,
            )
            else -> {
                // Draw editor only overwrites local files and content URIs; remote paths always use Save as..
                val formatName = displayName.ifBlank { normalized }
                if (!ImageSavePlan.isWritable(formatName)) {
                    ImageSaveBlock.FORMAT_NOT_WRITABLE
                } else {
                    ImageSaveBlock.READ_ONLY
                }
            }
        }
    }

    private fun blockForContentUri(
        uri: String,
        displayName: String,
        isResourceReadOnly: Boolean,
        openContentHeader: ((String) -> ContentHeaderProbe)?,
    ): ImageSaveBlock? {
        val probe = openContentHeader?.invoke(uri)
        val formatName = displayName.ifBlank { uri }
        return when {
            probe is ContentHeaderProbe.Missing -> ImageSaveBlock.MISSING
            !ImageSavePlan.isWritable(formatName) -> ImageSaveBlock.FORMAT_NOT_WRITABLE
            isResourceReadOnly -> ImageSaveBlock.READ_ONLY
            probe is ContentHeaderProbe.Bytes &&
                ImageSavePlan.isMultiFrameHeader(probe.header, probe.length) -> ImageSaveBlock.MULTI_FRAME
            else -> null
        }
    }

    fun probeContentHeader(resolver: ContentResolver, uriString: String): ContentHeaderProbe {
        return try {
            val stream = resolver.openInputStream(Uri.parse(uriString))
                ?: return ContentHeaderProbe.Missing
            stream.use { input ->
                val header = ByteArray(ImageSavePlan.HEADER_PROBE_BYTES)
                var read = 0
                while (read < header.size) {
                    val count = input.read(header, read, header.size - read)
                    if (count < 0) break
                    read += count
                }
                ContentHeaderProbe.Bytes(header, read)
            }
        } catch (_: FileNotFoundException) {
            ContentHeaderProbe.Missing
        } catch (_: SecurityException) {
            ContentHeaderProbe.Unreadable
        } catch (_: IllegalArgumentException) {
            ContentHeaderProbe.Unreadable
        }
    }

    sealed class ContentHeaderProbe {
        data object Missing : ContentHeaderProbe()
        data object Unreadable : ContentHeaderProbe()
        class Bytes(val header: ByteArray, val length: Int) : ContentHeaderProbe()
    }
}
