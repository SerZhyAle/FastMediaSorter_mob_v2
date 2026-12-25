package com.sza.fastmediasorter.ui.launcher.menu

import com.sza.fastmediasorter.domain.model.launcher.AppCategoryColor
import com.sza.fastmediasorter.domain.model.launcher.InstalledApp
import com.sza.fastmediasorter.domain.model.launcher.LauncherAllAppsPreviewGeometry

data class LauncherAppGroupSection(
    val key: String,
    val title: String,
    val apps: List<LauncherAppGridAdapter.AppItem>,
    val isExpanded: Boolean,
    val isPreview: Boolean = false,
    val isSingleApp: Boolean = false,
    // Category groups retain their own tile and reorder behavior.
    val isCategory: Boolean = false,
    // S4976: the group background of a category; null draws the neutral tile ("Unknown", letter groups).
    val color: AppCategoryColor? = null,
    // S5150: drawn as a full-width header, which is what keeps it on its own row under "Unknown".
    val isAllApps: Boolean = false,
    // Draws the apps with no header above them: a search result is one flat list.
    val isHeaderless: Boolean = false,
)

/** Keeps the launcher-specific alphabetical presentation beside the All Apps screen. */
class LauncherAlphabeticalAppGroupManager {

    fun groupApps(
        apps: List<InstalledApp>,
        columns: Int,
        expandedKeys: Set<String>,
        previewRows: Int,
    ): List<LauncherAppGroupSection> {
        if (apps.isEmpty()) return emptyList()
        val appItems = apps.map(::toItem)
        val rows = previewRows.coerceAtLeast(LauncherAllAppsPreviewGeometry.MIN_PREVIEW_ROWS)
        val previewCount = (columns.coerceAtLeast(1) * rows).coerceAtMost(appItems.size)
        val letterGroups = appItems.groupBy { groupKey(it.label) }
            .toSortedMap(::compareGroupKeys)
            .map { (key, groupedApps) ->
                LauncherAppGroupSection(
                    key = key,
                    title = key,
                    apps = groupedApps,
                    isExpanded = key in expandedKeys,
                    isSingleApp = groupedApps.size == 1,
                )
            }
        return listOf(
            LauncherAppGroupSection(
                key = KEY_PREVIEW,
                title = "",
                apps = if (KEY_PREVIEW in expandedKeys) appItems else appItems.take(previewCount),
                isExpanded = KEY_PREVIEW in expandedKeys,
                isPreview = true,
            ),
        ) + letterGroups
    }

    /**
     * Search results as one headerless list in the incoming order. The browse layout would show a match
     * twice (preview block and letter group), and category groups once per assigned category.
     */
    fun searchResults(apps: List<InstalledApp>): List<LauncherAppGroupSection> {
        if (apps.isEmpty()) return emptyList()
        return listOf(
            LauncherAppGroupSection(
                key = KEY_SEARCH,
                title = "",
                apps = apps.map(::toItem),
                isExpanded = true,
                isHeaderless = true,
            ),
        )
    }

    private fun toItem(app: InstalledApp) = LauncherAppGridAdapter.AppItem(
        id = app.packageName,
        label = app.label,
        iconFile = app.iconFile,
        iconVersion = app.lastUpdateTime,
    )

    private fun groupKey(label: String): String {
        val first = label.trim().firstOrNull()?.uppercaseChar() ?: return SYMBOL_GROUP
        return if (first in 'A'..'Z' || isCyrillicLetter(first)) first.toString() else SYMBOL_GROUP
    }

    private fun compareGroupKeys(first: String, second: String): Int = when {
        first == second -> 0
        first == SYMBOL_GROUP -> -1
        second == SYMBOL_GROUP -> 1
        first[0] in 'A'..'Z' && isCyrillicLetter(second[0]) -> -1
        isCyrillicLetter(first[0]) && second[0] in 'A'..'Z' -> 1
        isCyrillicLetter(first[0]) -> CYRILLIC_ALPHABET.indexOf(first[0]) - CYRILLIC_ALPHABET.indexOf(second[0])
        else -> first.compareTo(second)
    }

    companion object {
        /** S2304: read by the panel, which binds an expand route to a swipe. */
        const val KEY_PREVIEW = "preview"
        private const val SYMBOL_GROUP = "#"
        private const val KEY_SEARCH = "search"

        /**
         * S3752: the Russian and Ukrainian alphabets merged in dictionary order. A code-point range cannot
         * stand in for it - Ё, Є, І, Ї and Ґ all sit outside U+0410..U+042F, so a range sent them to '#'.
         */
        private const val CYRILLIC_ALPHABET = "АБВГҐДЕЁЄЖЗИІЇЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ"

        /** Decides which alphabet a label's first letter groups and sorts under. */
        fun isCyrillicLetter(char: Char): Boolean = char in CYRILLIC_ALPHABET
    }
}
