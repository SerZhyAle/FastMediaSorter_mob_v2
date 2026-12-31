package com.sza.fastmediasorter.domain.model.search

import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.utils.SafHelper
import java.net.URLEncoder

/**
 * Quick filter chips shown at the top of the Unified Search screen.
 * Pinned with @SerializedName so persisted [SavedSearchEntry] blobs survive R8 obfuscation.
 */
enum class UnifiedSearchQuickFilter {
    @SerializedName("PHOTOS")
    PHOTOS,

    @SerializedName("VIDEOS")
    VIDEOS,

    @SerializedName("AUDIO")
    AUDIO,

    @SerializedName("DOCUMENTS")
    DOCUMENTS,

    @SerializedName("FAVORITES")
    FAVORITES,

    @SerializedName("LARGE_FILES")
    LARGE_FILES,

    @SerializedName("RECENT")
    RECENT;

    val isMediaTypeChip: Boolean
        get() = this == PHOTOS || this == VIDEOS || this == AUDIO || this == DOCUMENTS
}

/** Active query and selected quick filter chips in Unified Search. */
data class UnifiedSearchFilter(
    val query: String = "",
    val quickFilters: Set<UnifiedSearchQuickFilter> = emptySet(),
) {
    fun isEmpty(): Boolean = query.isBlank() && quickFilters.isEmpty()
}

/** Why a configured source was excluded from the current unified search pass. */
enum class SkippedSourceReason {
    PIN_LOCKED,
    OFFLINE,
    DISABLED,
}

/** One configured source skipped during search, rendered in the compact skipped-sources banner. */
data class SkippedSearchSource(
    val resourceId: Long,
    val resourceName: String,
    val reason: SkippedSourceReason,
)

/** One matched file together with its owning source and derived parent/subfolder metadata. */
data class UnifiedSearchResultItem(
    val file: MediaFile,
    val resourceId: Long,
    val resourceName: String,
    val resourceType: ResourceType,
    val sourceRootPath: String,
    val subfolderDisplay: String,
    val parentFolderPath: String,
    val isFavorite: Boolean,
    val fromCache: Boolean,
)

/** Aggregated result of one cross-source search pass. */
data class UnifiedSearchOutcome(
    val results: List<UnifiedSearchResultItem>,
    val searchedSourceNames: List<String>,
    val skippedSources: List<SkippedSearchSource>,
    val usedCachedRemote: Boolean,
    val hasRefreshableRemoteSources: Boolean,
)

/** Persisted reusable search query + filter combination. */
data class SavedSearchEntry(
    @SerializedName("id")
    val id: String,
    @SerializedName("name")
    val name: String,
    @SerializedName("query")
    val query: String,
    @SerializedName("quickFilters")
    val quickFilters: Set<UnifiedSearchQuickFilter> = emptySet(),
    @SerializedName("createdAtMs")
    val createdAtMs: Long = 0L,
)

/** Derived parent folder path (for Browse navigation) and relative subfolder display string. */
data class DerivedSearchLocation(
    val parentFolderPath: String,
    val subfolderDisplay: String,
)

/**
 * Pure matching, hidden-file, and subfolder-derivation rules for Unified Search.
 */
object UnifiedSearchQueryMatcher {

    const val LARGE_FILE_MIN_BYTES: Long = 50L * 1024L * 1024L
    const val RECENT_WINDOW_MILLIS: Long = 7L * 24L * 60L * 60L * 1000L

    private const val CONTENT_URI_PREFIX = "content://"
    private const val DOCUMENT_SEGMENT = "/document/"

    private val PHOTO_TYPES = setOf(MediaType.IMAGE, MediaType.GIF)
    private val VIDEO_TYPES = setOf(MediaType.VIDEO)
    private val AUDIO_TYPES = setOf(MediaType.AUDIO)
    private val DOCUMENT_TYPES = setOf(
        MediaType.TEXT,
        MediaType.PDF,
        MediaType.EPUB,
        MediaType.OFFICE_DOCUMENT,
    )

    /** Returns true when [file] matches the text query and all selected quick-filter chips. */
    fun matches(
        file: MediaFile,
        isFavorite: Boolean,
        filter: UnifiedSearchFilter,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val favoritesOk = UnifiedSearchQuickFilter.FAVORITES !in filter.quickFilters || isFavorite
        val largeOk = UnifiedSearchQuickFilter.LARGE_FILES !in filter.quickFilters ||
            file.size >= LARGE_FILE_MIN_BYTES
        val recentOk = UnifiedSearchQuickFilter.RECENT !in filter.quickFilters ||
            isRecent(file, nowMs)
        return !file.isDirectory &&
            matchesQuery(file.name, filter.query) &&
            matchesMediaTypeChips(file.type, filter.quickFilters) &&
            favoritesOk &&
            largeOk &&
            recentOk
    }

    private fun isRecent(file: MediaFile, nowMs: Long): Boolean {
        val timestamp = effectiveTimestamp(file)
        return timestamp > 0L && nowMs - timestamp <= RECENT_WINDOW_MILLIS
    }

    /** Returns true when [file] is hidden by source attributes or leading dot convention. */
    fun isHiddenFile(file: MediaFile): Boolean {
        if (file.attributes?.hidden == true) return true
        val trimmedName = file.name.trim()
        return trimmedName.startsWith('.')
    }

    /** Returns the best available modified/created epoch millis for sorting and Recent filtering. */
    fun effectiveTimestamp(file: MediaFile): Long =
        if (file.lastModified > 0L) file.lastModified else file.createdDate

    /**
     * Derives the parent folder path (passed to BrowseActivity) and human-readable relative
     * subfolder path shown beside the source name in a search result row.
     */
    fun deriveParentAndSubfolder(
        sourceRootPath: String,
        filePath: String,
        cloudDisplayPath: String? = null,
    ): DerivedSearchLocation =
        if (filePath.startsWith(CONTENT_URI_PREFIX)) {
            deriveDocumentLocation(sourceRootPath, filePath)
        } else {
            derivePathLocation(sourceRootPath, filePath, cloudDisplayPath)
        }

    /**
     * A system-picker address keeps its folders inside one percent-encoded document id, so splitting
     * it at the last slash yields the URI keyword "document" instead of a folder.
     */
    private fun deriveDocumentLocation(sourceRootPath: String, filePath: String): DerivedSearchLocation {
        val parentId = SafHelper.documentIdOf(filePath)?.substringBeforeLast('/', "").orEmpty()
        val rootId = SafHelper.documentIdOf(sourceRootPath)
        val isBelowRoot = rootId != null && isChildDocumentId(parentId, rootId)
        // An id the root does not prefix (virtual collection) still names the folder to open.
        val opensParent = parentId.isNotEmpty() && (rootId == null || isBelowRoot)
        return DerivedSearchLocation(
            parentFolderPath = if (opensParent) siblingDocumentUri(filePath, parentId) else sourceRootPath,
            subfolderDisplay = if (isBelowRoot) parentId.removePrefix(rootId.orEmpty()).trimStart('/') else "",
        )
    }

    /** A volume root id ends with ':' and takes its children without a slash. */
    private fun isChildDocumentId(candidate: String, rootId: String): Boolean =
        candidate.length > rootId.length &&
            candidate.startsWith(rootId) &&
            (rootId.endsWith(':') || candidate[rootId.length] == '/')

    private fun siblingDocumentUri(documentUri: String, documentId: String): String {
        val encodedId = URLEncoder.encode(documentId, Charsets.UTF_8.name()).replace("+", "%20")
        return documentUri.substringBeforeLast(DOCUMENT_SEGMENT) + DOCUMENT_SEGMENT + encodedId
    }

    private fun derivePathLocation(
        sourceRootPath: String,
        filePath: String,
        cloudDisplayPath: String?,
    ): DerivedSearchLocation {
        val cleanRoot = sourceRootPath.trimEnd('/', '\\')
        val normalizedFilePath = filePath.trimEnd('/', '\\')
        val lastSlash = normalizedFilePath.lastIndexOf('/')
        val parentPath = if (lastSlash > 0) {
            normalizedFilePath.substring(0, lastSlash)
        } else {
            cleanRoot
        }

        val displaySource = cloudDisplayPath?.takeIf { it.isNotBlank() } ?: normalizedFilePath
        val displayParent = displaySource.substringBeforeLast('/', "")
        val relative = when {
            cloudDisplayPath != null -> displayParent.trimStart('/')
            cleanRoot.isNotEmpty() && parentPath.startsWith(cleanRoot, ignoreCase = true) ->
                parentPath.removePrefix(cleanRoot).trimStart('/')
            else -> ""
        }
        return DerivedSearchLocation(
            parentFolderPath = parentPath.ifBlank { cleanRoot },
            subfolderDisplay = relative,
        )
    }

    private fun matchesQuery(fileName: String, rawQuery: String): Boolean {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return true
        val lowerName = fileName.lowercase()
        val tokens = trimmed.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        return tokens.all { token ->
            if (token.startsWith('.') && token.length > 1) {
                lowerName.endsWith(token) || lowerName.contains(token)
            } else {
                lowerName.contains(token)
            }
        }
    }

    private fun matchesMediaTypeChips(
        type: MediaType,
        quickFilters: Set<UnifiedSearchQuickFilter>,
    ): Boolean {
        val selectedTypeChips = quickFilters.filter { it.isMediaTypeChip }
        if (selectedTypeChips.isEmpty()) return true
        return selectedTypeChips.any { chip ->
            when (chip) {
                UnifiedSearchQuickFilter.PHOTOS -> type in PHOTO_TYPES
                UnifiedSearchQuickFilter.VIDEOS -> type in VIDEO_TYPES
                UnifiedSearchQuickFilter.AUDIO -> type in AUDIO_TYPES
                UnifiedSearchQuickFilter.DOCUMENTS -> type in DOCUMENT_TYPES
                else -> false
            }
        }
    }
}
