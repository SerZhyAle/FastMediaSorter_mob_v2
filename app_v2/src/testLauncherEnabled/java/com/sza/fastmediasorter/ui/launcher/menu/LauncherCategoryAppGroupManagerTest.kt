package com.sza.fastmediasorter.ui.launcher.menu

import com.sza.fastmediasorter.domain.model.launcher.AppCategory
import com.sza.fastmediasorter.domain.model.launcher.AppCategoryCatalog
import com.sza.fastmediasorter.domain.model.launcher.InstalledApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherCategoryAppGroupManagerTest {
    private val manager = LauncherCategoryAppGroupManager()
    private val apps = listOf(
        InstalledApp("a", "A", 0, 0, 0, false, null),
        InstalledApp("b", "B", 0, 0, 0, false, null),
    )
    private val catalog = AppCategoryCatalog(
        listOf(AppCategory("user:one", "One", null)),
        emptyList(),
        mapOf("a" to setOf("user:one")),
        emptySet(),
    )

    private fun groups(expanded: Set<String>, input: List<InstalledApp> = apps) = manager.groupApps(
        input,
        catalog,
        expanded,
        { it.name.orEmpty() },
        "Other",
        "All",
    )

    @Test
    fun `groups default to collapsed and retain category membership`() {
        val result = groups(emptySet())
        assertEquals(listOf("One", "Other", "All"), result.map { it.title })
        assertEquals(listOf("a", "b"), result.dropLast(1).map { it.apps.single().id })
        assertTrue(result.none { it.isExpanded })
    }

    @Test
    fun `only explicitly expanded categories open`() {
        val result = groups(setOf("category:user:one"))
        assertTrue(result.first().isExpanded)
        assertTrue(result.drop(1).none { it.isExpanded })
    }

    @Test
    fun `all group closes the list with every app once in name order`() {
        val all = groups(emptySet(), apps.reversed()).last()
        assertEquals(LauncherCategoryAppGroupManager.KEY_ALL, all.key)
        assertEquals(listOf("a", "b"), all.apps.map { it.id })
    }

    @Test
    fun `fixed groups are not offered for reordering`() {
        assertEquals(listOf("user:one"), manager.displayedCategoryIds(groups(emptySet())))
    }

    @Test
    fun `no apps draw no group`() {
        assertTrue(groups(emptySet(), emptyList()).isEmpty())
    }
}
