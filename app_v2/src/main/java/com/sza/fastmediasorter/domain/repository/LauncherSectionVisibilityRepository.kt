package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation

/**
 * Domain port for section collapse/expansion state on the launcher desktop.
 *
 * Address a section by its header cell's [screenIndex] and encoded [sectionTarget] together, never by
 * its row. S2317: the target alone is not an identity - the starter set seeds one `SECTION_WIDGETS`
 * header per screen, so a key without the screen folds both of them with one tap.
 *
 * This port is read only after a cell has been written and never while an anchor is being chosen.
 */
interface LauncherSectionVisibilityRepository {

    fun isCollapsed(orientation: LauncherOrientation, screenIndex: Int, sectionTarget: String): Boolean

    fun reveal(orientation: LauncherOrientation, screenIndex: Int, sectionTarget: String)

    fun setExpanded(orientation: LauncherOrientation, screenIndex: Int, sectionTarget: String, expanded: Boolean)

    /**
     * FMSAND-5678: returns every desktop section of both orientations and every screen to its default
     * fold state. Part of the launcher reset: the re-seeded desktop reuses the same section targets, so
     * a fold that survived would close a section of the fresh desktop.
     */
    fun clearAll()
}
