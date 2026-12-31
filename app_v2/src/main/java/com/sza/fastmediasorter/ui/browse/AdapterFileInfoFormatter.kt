package com.sza.fastmediasorter.ui.browse

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.UnitSystemEntryPoint
import com.sza.fastmediasorter.core.format.BidiText
import com.sza.fastmediasorter.core.util.formatFileSize
import com.sza.fastmediasorter.core.util.formatMediaDuration
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.util.VirtualPathUtils
import com.sza.fastmediasorter.utils.SafHelper
import dagger.hilt.android.EntryPointAccessors
import timber.log.Timber

/**
 * Formatting helpers for MediaFileAdapter list items. The size- and date-bearing builders take a
 * [Context] because the unit label is a localized resource (S2351) and because the measurement system
 * that decides the date order is resolved through it (S2795).
 */
object AdapterFileInfoFormatter {

    private const val ZERO_WIDTH_SPACE = '​'

    // S2795: this object is not in the injection graph, so it resolves the seam the way the project's
    // other out-of-graph surfaces do. The application-scoped singletons behind it are safe to hold; the
    // system itself is read per call, which is what makes a switched setting show on the next bind.
    @Volatile
    private var cachedSeam: UnitSystemEntryPoint? = null

    private fun seam(context: Context): UnitSystemEntryPoint = cachedSeam ?: EntryPointAccessors
        .fromApplication(context.applicationContext, UnitSystemEntryPoint::class.java)
        .also { cachedSeam = it }

    /**
     * Date and time in the user's measurement system - year-first and 24-hour under metric, the
     * American order and a 12-hour clock under imperial (S2795). The pattern is no longer chosen here:
     * a row that picks its own would drift from the same value shown in a dialog beside it.
     */
    fun formatTimestamp(context: Context, millis: Long): String = formatMoment(context, Quantity.DateTime(millis))

    /** Short date (no time) in the user's measurement system for compact grid tile metadata. */
    fun formatShortDate(context: Context, millis: Long): String = formatMoment(context, Quantity.Date(millis))

    private fun formatFolderChildCount(context: Context, childCount: Int?): String = when {
        // Remote folders arrive with null until lazy visible counting resolves them; never show "Empty folder".
        childCount == null -> ""
        childCount == 0 -> context.getString(R.string.empty_folder)
        else -> context.resources.getQuantityString(R.plurals.folder_item_count_plural, childCount, childCount)
    }

    private fun formatMoment(context: Context, moment: Quantity): String {
        val entryPoint = seam(context)
        val text = entryPoint.quantityFormatter().format(moment, entryPoint.unitSystemProvider().value)
        return BidiText.forceLtrNumbers(text)
    }

    /** Compact single-line metadata for grid tiles: item count for folders, size and short date for files. */
    fun buildGridMetaLine(context: Context, file: MediaFile): String {
        if (file.isDirectory) {
            return formatFolderChildCount(context, file.childCount)
        }
        val sizeSegment = if (file.size > 0) formatFileSize(context, file.size) else null
        val dateMillis = file.exifDateTime ?: file.createdDate.takeIf { it > 0L }
        val dateSegment = dateMillis?.let { formatShortDate(context, it) }
        return BidiText.joinSegments(listOfNotNull(sizeSegment, dateSegment))
    }

    /**
     * A file name with line-break opportunities after `_`, `-` and every `.`, so a name with no
     * space breaks at a separator instead of one character before the extension ("..133936.jp" / "g").
     * The dot break lands before the extension, so the extension moves to the next line as a whole
     * chunk - for a single-dot name like "DRACULA2.JPG" that dot is the only separator, and skipping
     * it left TextView no break point at all, tearing the extension itself ("DRACULA2.JP" / "G").
     * A right-to-left name is additionally isolated so the extension stays at the end (S5410).
     */
    fun buildWrappableFileName(name: String): String {
        val out = StringBuilder(name.length)
        name.forEachIndexed { index, ch ->
            out.append(ch)
            val isSeparator = ch == '_' || ch == '-' || ch == '.'
            val hasNext = index < name.lastIndex
            if (isSeparator && hasNext && !name[index + 1].isWhitespace()) out.append(ZERO_WIDTH_SPACE)
        }
        return BidiText.isolateFileName(out.toString())
    }

    /** "Artist - Title" for the top line in audio-only mode. Falls back to filename if metadata absent. */
    fun buildAudioDisplayName(file: MediaFile): String {
        val result = when {
            !file.artist.isNullOrBlank() && !file.title.isNullOrBlank() -> "${file.artist} - ${file.title}"
            !file.artist.isNullOrBlank() -> file.artist
            !file.title.isNullOrBlank() -> file.title
            else -> BidiText.isolateFileName(file.name)
        }
        // Guard against invisible characters from malformed ID3 tags (BOM, NUL, etc.)
        val trimmed = result.trim()
        if (trimmed.isEmpty() || trimmed.all { it.code < 32 || it == ' ' || it == '\uFEFF' }) {
            Timber.w(
                "buildAudioDisplayName: invisible result for '${file.name}' | " +
                    "artist.codes=${file.artist?.map { it.code }?.take(8)} | " +
                    "title.codes=${file.title?.map { it.code }?.take(8)}"
            )
            return BidiText.isolateFileName(file.name)
        }
        return result
    }

    /** "size • date • duration" for the bottom line in audio-only mode. */
    fun buildAudioDetailLine(context: Context, file: MediaFile): String {
        val size = if (file.size > 0) formatFileSize(context, file.size) else null
        val date = if (file.createdDate > 0) formatTimestamp(context, file.createdDate) else null
        val duration = formatDuration(file.duration)
        return BidiText.joinSegments(listOfNotNull(size, date, duration))
    }

    /** Rich info line: resolution/duration for media, item count for folders, size+date otherwise. */
    fun buildFileInfo(context: Context, file: MediaFile): String {
        if (file.isDirectory) {
            return formatFolderChildCount(context, file.childCount)
        }

        val legacyInfo = buildLegacyFileInfo(context, file)
        // S0210: trailing size segment for rich rows; hidden when size unknown (FTP, partial metadata).
        val sizeSegment = if (file.size > 0) formatFileSize(context, file.size) else null
        val dateSegment = file.createdDate.takeIf { it > 0L }?.let { formatTimestamp(context, it) }

        return when (file.type) {
            MediaType.AUDIO -> {
                val hasMetadata = !file.artist.isNullOrBlank() || !file.title.isNullOrBlank()
                val duration = formatDuration(file.duration)
                if (hasMetadata) {
                    val audioTitle = when {
                        !file.artist.isNullOrBlank() && !file.title.isNullOrBlank() -> "${file.artist} - ${file.title}"
                        !file.artist.isNullOrBlank() -> file.artist
                        else -> file.title ?: file.name
                    }
                    BidiText.joinSegments(listOfNotNull(audioTitle, duration, sizeSegment, dateSegment))
                } else {
                    // legacyInfo already contains size and date - do not duplicate them here.
                    if (duration != null) BidiText.joinSegments(listOf(duration, legacyInfo)) else legacyInfo
                }
            }

            MediaType.VIDEO -> {
                val resolution = formatResolution(file.width, file.height)
                val duration = formatDuration(file.duration)
                val parts = listOfNotNull(resolution, duration, sizeSegment, dateSegment)
                if (parts.isNotEmpty()) BidiText.joinSegments(parts) else legacyInfo
            }

            MediaType.IMAGE, MediaType.GIF -> {
                val resolution = formatResolution(file.width, file.height)
                val imageDateMillis = file.exifDateTime ?: file.createdDate.takeIf { it > 0L }
                val dateTaken = imageDateMillis?.let { formatTimestamp(context, it) }
                val parts = listOfNotNull(resolution, sizeSegment, dateTaken)
                if (parts.isNotEmpty()) BidiText.joinSegments(parts) else legacyInfo
            }

            else -> legacyInfo
        }
    }

    /** Formats positive media dimensions as `WxH`, or null when dimensions are absent/unknown. */
    internal fun formatResolution(width: Int?, height: Int?): String? =
        if ((width ?: 0) > 0 && (height ?: 0) > 0) "${width}x$height" else null

    /**
     * Returns the immediate parent folder name for a file shown inside a flat subfolder listing,
     * or null when the file sits directly in [basePath] or is itself a folder.
     */
    fun extractSubfolderHint(file: MediaFile, basePath: String?): String? = when {
        file.isDirectory || basePath.isNullOrBlank() -> null
        SafHelper.isContentUri(file.path) -> extractDocumentSubfolderHint(file.path, basePath)
        else -> extractPathSubfolderHint(file, basePath)
    }

    private fun extractPathSubfolderHint(file: MediaFile, basePath: String): String? {
        val rawPath = (file.cloudDisplayPath?.takeIf { it.isNotBlank() } ?: file.path)
            .replace('\\', '/')
            .trimEnd('/')
        val normalizedBase = basePath.replace('\\', '/').trimEnd('/')
        val lastSlash = rawPath.lastIndexOf('/')
        val parentPath = if (lastSlash > 0) rawPath.substring(0, lastSlash) else ""
        val isUnderBase = parentPath.startsWith("$normalizedBase/", ignoreCase = true)
        val allowExternal = !file.cloudDisplayPath.isNullOrBlank() || VirtualPathUtils.isVirtualPath(normalizedBase)
        val isValidParent = parentPath.isNotEmpty() &&
            !parentPath.equals(normalizedBase, ignoreCase = true) &&
            (isUnderBase || allowExternal)
        return if (isValidParent) {
            parentPath.substringAfterLast('/').takeIf { it.isNotBlank() && !it.endsWith(':') }
        } else {
            null
        }
    }

    // A document URI holds its folders inside one encoded segment, so splitting the URI on `/` names
    // the provider's "document" keyword. Opaque ids carry no folders and yield no hint.
    private fun extractDocumentSubfolderHint(documentUri: String, baseUri: String): String? {
        val parentId = SafHelper.documentIdOf(documentUri)?.substringBeforeLast('/', "").orEmpty()
        val baseId = SafHelper.documentIdOf(baseUri).orEmpty()
        // A volume root id ends with `:` and already separates the volume from its first folder.
        val basePrefix = if (baseId.endsWith(':')) baseId else "$baseId/"
        return parentId
            .takeIf { baseId.isNotEmpty() && it.startsWith(basePrefix) }
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.takeIf { it.isNotBlank() }
    }

    /** Prepends a short subfolder hint to [infoLine] when present. */
    fun prependSubfolderHint(subfolderHint: String?, infoLine: String): String =
        if (subfolderHint.isNullOrBlank()) {
            infoLine
        } else {
            BidiText.joinSegments(listOf(subfolderHint, infoLine))
        }

    private fun buildLegacyFileInfo(context: Context, file: MediaFile): String {
        // Hide invalid FTP metadata (size=0 or date=1970-01-01)
        val size = if (file.size > 0) formatFileSize(context, file.size) else "-"
        val date = if (file.createdDate > 0) formatTimestamp(context, file.createdDate) else "-"
        return BidiText.joinSegments(listOf(size, date))
    }

    private fun formatDuration(durationMs: Long?): String? = formatMediaDuration(durationMs)
}
