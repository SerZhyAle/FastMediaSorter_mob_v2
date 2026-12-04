package com.sza.fastmediasorter.wear.domain.repository

/**
 * Domain port for the open groups of a grouped watch screen, kept across launches.
 *
 * A group is addressed by its screen key and its string resource id. A group nobody has touched, and
 * one this build no longer names, is collapsed.
 */
interface WearSectionExpansionRepository {

    fun isExpanded(screenKey: String, id: Int): Boolean

    fun setExpanded(screenKey: String, id: Int, expanded: Boolean)

    fun forget(screenKey: String)
}
