package com.sza.fastmediasorter.ui.launcher.menu

import com.sza.fastmediasorter.domain.model.LocaleNameCollator
import com.sza.fastmediasorter.domain.model.launcher.AppCategory
import com.sza.fastmediasorter.domain.model.launcher.AppCategoryCatalog
import com.sza.fastmediasorter.domain.model.launcher.InstalledApp
import java.util.Locale

/**
 * S4530: the all-apps list as category groups.
 *
 * An app appears once in every category it is assigned to; an app with none goes to "Unknown", which
 * follows the categories and never moves. A category with no installed app is not drawn, yet stays in the
 * catalog so it can still be chosen for an app (strategic §3.1).
 *
 * S5150: "All" closes the list. It holds every app once and is ordered by name whatever order the incoming
 * list has, so neither the category assignments nor the screen's reverse toggle reach it.
 */
class LauncherCategoryAppGroupManager {

    fun groupApps(
        apps: List<InstalledApp>,
        catalog: AppCategoryCatalog,
        expandedKeys: Set<String>,
        labelOf: (AppCategory) -> String,
        unknownLabel: String,
        allLabel: String,
    ): List<LauncherAppGroupSection> {
        val membersById = HashMap<String, MutableList<InstalledApp>>()
        val unknown = mutableListOf<InstalledApp>()
        apps.forEach { app ->
            val ids = catalog.categoryIdsOf(app.packageName)
            if (ids.isEmpty()) unknown += app
            ids.forEach { membersById.getOrPut(it) { mutableListOf() } += app }
        }
        val sections = catalog.orderedCategories(labelOf).mapNotNull { category ->
            val members = membersById[category.id] ?: return@mapNotNull null
            section(KEY_PREFIX + category.id, labelOf(category), members, expandedKeys)
                .copy(color = category.color)
        }
        val unknownSection = unknown.takeIf { it.isNotEmpty() }
            ?.let { section(KEY_UNKNOWN, unknownLabel, it, expandedKeys) }
        val allSection = apps.takeIf { it.isNotEmpty() }
            ?.let { section(KEY_ALL, allLabel, sortedByName(it), expandedKeys).copy(isAllApps = true) }
        return sections + listOfNotNull(unknownSection, allSection)
    }

    /** The category ids in drawn order, the fixed groups left out - the move use case reorders exactly these. */
    fun displayedCategoryIds(sections: List<LauncherAppGroupSection>): List<String> = sections
        .filter { it.isCategory && it.key != KEY_UNKNOWN && !it.isAllApps }
        .map { it.key.removePrefix(KEY_PREFIX) }

    /** A locale collator rather than a code-point compare, which would put the Russian "ё" after "я". */
    private fun sortedByName(apps: List<InstalledApp>): List<InstalledApp> = apps.sortedWith(
        compareBy<InstalledApp, String>(LocaleNameCollator.comparator(Locale.getDefault())) { it.label }
            .thenBy { it.packageName },
    )

    private fun section(
        key: String,
        title: String,
        members: List<InstalledApp>,
        expandedKeys: Set<String>,
    ) = LauncherAppGroupSection(
        key = key,
        title = title,
        apps = members.map(::toItem),
        isExpanded = key in expandedKeys,
        isCategory = true,
    )

    private fun toItem(app: InstalledApp) = LauncherAppGridAdapter.AppItem(
        id = app.packageName,
        label = app.label,
        iconFile = app.iconFile,
        iconVersion = app.lastUpdateTime,
    )

    companion object {
        const val KEY_PREFIX = "category:"

        /** No category id can collide with these: stored ids carry a "system:" or "user:" prefix. */
        const val KEY_UNKNOWN = "category:unknown"
        const val KEY_ALL = "category:all"

        fun isCategoryKey(key: String): Boolean = key.startsWith(KEY_PREFIX)
    }
}
