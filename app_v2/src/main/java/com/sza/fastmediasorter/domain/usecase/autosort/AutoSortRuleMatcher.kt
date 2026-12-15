package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.autosort.AutoSortMediaFlags
import com.sza.fastmediasorter.domain.model.autosort.AutoSortNameMatchMode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortSubfolderMode
import com.sza.fastmediasorter.util.CaptureFileNamer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Pure matching, destination-path resolution, and counter-suffix conflict resolution
 * for auto-sorting rules.
 */
object AutoSortRuleMatcher {

    private val ARCHIVE_EXTENSIONS = setOf(
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "iso", "cab", "apk",
    )

    private val DOCUMENT_EXTENSIONS = setOf(
        "txt", "md", "log", "json", "xml", "csv", "pdf", "epub", "doc", "docx", "rtf", "odt",
    )

    private val yearFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyy", Locale.US)
    }

    private val monthFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM", Locale.US)
    }

    fun matches(rule: AutoSortRule, file: MediaFile, nowMs: Long): Boolean {
        if (!rule.isEnabled || file.isDirectory) return false
        return matchesMediaType(rule.mediaTypesMask, file) &&
            matchesName(rule.namePattern, rule.nameMatchMode, file.name) &&
            matchesSize(rule.minSizeBytes, rule.maxSizeBytes, file.size) &&
            matchesAge(rule.minAgeDays, rule.maxAgeDays, file.createdDate, nowMs)
    }

    private fun matchesMediaType(mask: Int, file: MediaFile): Boolean {
        if (mask == AutoSortMediaFlags.ALL) return true
        val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
        val isPhoto = file.type == MediaType.IMAGE || file.type == MediaType.GIF
        val isVideo = file.type == MediaType.VIDEO
        val isAudio = file.type == MediaType.AUDIO
        val isDoc = file.type.isDocumentFile() || ext in DOCUMENT_EXTENSIONS
        val isArchive = file.type == MediaType.BINARY_ARCHIVE || ext in ARCHIVE_EXTENSIONS
        return ((mask and AutoSortMediaFlags.PHOTOS) != 0 && isPhoto) ||
            ((mask and AutoSortMediaFlags.VIDEOS) != 0 && isVideo) ||
            ((mask and AutoSortMediaFlags.AUDIO) != 0 && isAudio) ||
            ((mask and AutoSortMediaFlags.DOCUMENTS) != 0 && isDoc) ||
            ((mask and AutoSortMediaFlags.ARCHIVES) != 0 && isArchive)
    }

    private fun matchesName(pattern: String?, mode: AutoSortNameMatchMode, fileName: String): Boolean {
        val needle = pattern?.trim().orEmpty()
        if (needle.isEmpty()) return true
        return when (mode) {
            AutoSortNameMatchMode.CONTAINS -> fileName.contains(needle, ignoreCase = true)
            AutoSortNameMatchMode.STARTS_WITH -> fileName.startsWith(needle, ignoreCase = true)
        }
    }

    private fun matchesSize(minBytes: Long?, maxBytes: Long?, size: Long): Boolean {
        val minOk = minBytes == null || size >= minBytes
        val maxOk = maxBytes == null || size <= maxBytes
        return minOk && maxOk
    }

    private fun matchesAge(minDays: Int?, maxDays: Int?, createdDateMs: Long, nowMs: Long): Boolean {
        if (minDays == null && maxDays == null) return true
        val ageMs = (nowMs - createdDateMs).coerceAtLeast(0L)
        val minOk = minDays == null || ageMs >= TimeUnit.DAYS.toMillis(minDays.toLong())
        val maxOk = maxDays == null || ageMs <= TimeUnit.DAYS.toMillis(maxDays.toLong())
        return minOk && maxOk
    }

    fun resolveDateSegments(file: MediaFile, mode: AutoSortSubfolderMode): List<String> {
        if (mode == AutoSortSubfolderMode.NONE) return emptyList()
        val timestamp = file.exifDateTime?.takeIf { it > 0L }
            ?: file.createdDate.takeIf { it > 0L }
            ?: System.currentTimeMillis()
        val date = Date(timestamp)
        val year = yearFormat.get()!!.format(date)
        return when (mode) {
            AutoSortSubfolderMode.NONE -> emptyList()
            AutoSortSubfolderMode.YEAR -> listOf(year)
            AutoSortSubfolderMode.YEAR_MONTH -> listOf(year, monthFormat.get()!!.format(date))
        }
    }

    fun resolveRelativeSubfolders(rule: AutoSortRule, file: MediaFile): List<String> {
        val explicit = rule.targetSubfolder
            ?.replace('\\', '/')
            ?.split('/')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && it != "." && it != ".." }
            .orEmpty()
        return explicit + resolveDateSegments(file, rule.subfolderMode)
    }

    /**
     * Picks [desiredName] when free in [existingNames] and [reservedNamesLower], otherwise
     * appends an incrementing counter suffix `(2)`, `(3)`, ... via [CaptureFileNamer.nextFreeName].
     */
    fun resolveTargetFileName(
        desiredName: String,
        existingNames: Set<String>,
        reservedNamesLower: MutableSet<String>,
    ): Pair<String, Boolean> {
        val existingLower = existingNames.map { it.lowercase(Locale.US) }.toSet()
        val resolved = CaptureFileNamer.nextFreeName(desiredName) { candidate ->
            val lower = candidate.lowercase(Locale.US)
            lower in existingLower || lower in reservedNamesLower
        }
        reservedNamesLower.add(resolved.lowercase(Locale.US))
        return resolved to (resolved != desiredName)
    }
}
