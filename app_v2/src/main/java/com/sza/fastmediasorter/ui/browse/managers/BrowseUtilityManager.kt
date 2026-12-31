package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.main.helpers.mediaTypeLabelRes
import com.sza.fastmediasorter.util.LimitedStorageReach
import com.sza.fastmediasorter.util.VirtualPathUtils
import com.sza.fastmediasorter.utils.SafHelper

/**
 * Utility functions for BrowseActivity UI string formatting.
 * Handles resource info generation for the title strip. The active-filter text is built by
 * BrowseStateUiUpdater, which reads the filter dialog's own labels.
 */
class BrowseUtilityManager(
    private val context: Context
) {

    /**
     * Builds resource info string for title display.
     * Format: "{name} ({count} files) • {path} • {selected}"
     * In subfolder mode: "{name} ({count} files) • {breadcrumb} • {selected}"
     * Active sort order is displayed by the toolbar sort button and not repeated here.
     */
    fun buildResourceInfo(state: BrowseState): String {
        val resource = state.resource ?: return ""

        // Don't show loading in title when layoutProgress is visible (center of screen)
        // to avoid duplicate "Loading" text
        if (state.loadingProgress > 0) {
            return resource.name
        }

        val selected = if (state.selectedFiles.isEmpty()) {
            ""
        } else {
            " • " + context.getString(R.string.browse_title_selected_count, state.selectedFiles.size)
        }

        val hasActiveFilter = isActiveUserFilter(state.filter, resource)
        val hasActiveTypeFilter = hasActiveFilter && state.filter?.mediaTypes != null

        // Add file count if available
        val totalFileCount = state.totalFileCount
        val fileCount = when {
            state.loadingProgress > 0 -> " (${state.loadingProgress}...)" // Show progress during scan
            totalFileCount != null && hasActiveFilter && state.mediaFiles.size != totalFileCount ->
                " (${state.mediaFiles.size}/$totalFileCount)"
            totalFileCount != null -> {
                val countPlurals = if (state.isSubfolderMode && state.mediaFiles.any { it.isDirectory }) {
                    R.plurals.folder_item_count_plural
                } else {
                    R.plurals.file_count_format_plural
                }
                " (" + context.resources.getQuantityString(
                    countPlurals,
                    totalFileCount,
                    totalFileCount
                ) + ")"
            }
            else -> " (${context.getString(R.string.counting)})"
        }

        // In subfolder mode the breadcrumb starts with the resource itself, so it replaces the name.
        val inSubfolderMode = state.isSubfolderMode && state.currentPath != null
        val title = if (inSubfolderMode) buildBreadcrumb(state, resource) else resource.name
        val pathDisplay = if (inSubfolderMode) "" else buildRootPathDisplay(resource, state.isCloudResource)

        // "All files" is the resource's promise; without all-files access only the media rows come
        // back, and the strip under the list says so - the label has to name what is delivered.
        // Omit "All Files" while an active media-type filter narrows the list so the header never
        // contradicts the active-filter banner underneath.
        val modeLabel = when {
            !resource.allFiles || hasActiveTypeFilter -> ""
            LimitedStorageReach.isReachLimited(context, resource) -> " • " + reachableTypesLabel()
            else -> " • " + context.getString(R.string.all_files)
        }

        // S0906: pathDisplay is blank for a cloud resource at root (no meaningful hierarchical
        // path to show) - omit its bullet segment instead of leaving a dangling "• •".
        val pathSegment = pathDisplay.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
        return "$title$fileCount$pathSegment$modeLabel$selected"
    }

    private fun reachableTypesLabel(): String {
        return LimitedStorageReach.TYPES_REACHABLE_WITHOUT_ALL_FILES
            .sortedBy { it.ordinal }
            .mapNotNull { mediaTypeLabelRes(it) }
            .joinToString(", ") { context.getString(it) }
    }

    // S0906: a cloud resource's path is an opaque provider id (e.g. "cloud://google_drive/<id>"),
    // not a hierarchical filesystem path - there is no meaningful "parent path" to show, and the
    // segment-matching logic below always misses (the last segment is an id, never the real
    // name), which used to leak the raw id string. Omit the path segment entirely for cloud.
    // S4483: a virtual collection ("virtual://all_audio") is an internal MediaStore scheme with no
    // location the user could open, so it gets the same empty segment.
    private fun buildRootPathDisplay(resource: MediaResource, isCloudResource: Boolean): String {
        val deviceName = resource.exchangeDeviceName?.takeIf { it.isNotBlank() }
        return when {
            deviceName != null -> deviceName
            resource.exchangeAccount != null -> context.getString(R.string.add_resource_my_devices)
            isCloudResource || VirtualPathUtils.isVirtualPath(resource.path) -> ""
            else -> formatNormalizedRootPath(resource.path, resource.name)
        }
    }

    private fun formatNormalizedRootPath(resourcePath: String, resourceName: String): String {
        val displayPath = SafHelper.formatDisplayPath(resourcePath)
        val normalizedPath = displayPath.trimEnd('/', '\\')
        val lastSegment = normalizedPath.substringAfterLast('/').substringAfterLast('\\')
        val parentPath = normalizedPath.substringBeforeLast('/', "").substringBeforeLast('\\', "")
        return when {
            normalizedPath.isEmpty() -> displayPath
            !lastSegment.equals(resourceName, ignoreCase = true) -> displayPath
            parentPath.isNotBlank() -> parentPath
            else -> displayPath
        }
    }

    /**
     * Builds a breadcrumb string for subfolder navigation.
     * Example: "SZAMEDIA > Photos > 2024"; the computer name leads for a resource shared by another device.
     */
    // S0906: reads the real folder-name stack tracked on BrowseState instead of re-deriving
    // a name from currentPath - a path segment is not a folder name for cloud resources
    // (opaque provider id).
    private fun buildBreadcrumb(state: BrowseState, resource: MediaResource): String {
        val device = resource.exchangeDeviceName?.takeIf { it.isNotBlank() }
        val folders = state.folderNameStack + listOfNotNull(state.currentFolderName)
        return (listOfNotNull(device, resource.name) + folders).joinToString(" > ")
    }
}

/**
 * True when [filter] narrows the list beyond [resource]'s own defaults.
 * For an all-files resource, any explicit media-type restriction narrows the list.
 */
internal fun isActiveUserFilter(filter: FileFilter?, resource: MediaResource?): Boolean {
    if (filter == null || filter.isEmpty()) return false
    val hasTypeFilter = filter.mediaTypes != null &&
        (resource?.allFiles == true || filter.mediaTypes != resource?.supportedMediaTypes)
    return !filter.nameContains.isNullOrBlank() ||
        filter.minDate != null ||
        filter.maxDate != null ||
        filter.minSizeMb != null ||
        filter.maxSizeMb != null ||
        hasTypeFilter ||
        filter.showSystemFolders
}
