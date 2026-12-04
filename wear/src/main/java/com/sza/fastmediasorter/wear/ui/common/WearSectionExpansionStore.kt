package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import com.sza.fastmediasorter.wear.domain.repository.WearSectionExpansionRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Remembers which groups of a grouped screen the user had opened (S2806).
 *
 * A watch screen leaves the composition the moment navigation pops it, and a row scrolled off a
 * `ScalingLazyColumn` has its composition recycled - so a flag kept in either place is gone by the
 * time the user looks again. This store outlives both, and [WearSectionExpansionRepository] carries
 * the choice across launches.
 *
 * A missing entry means COLLAPSED. That is what makes a report open as a short list of headings
 * without a second "never opened yet" state to carry: the first visit and a visit where everything
 * was closed are the same screen, so they may as well be the same record.
 *
 * S5162 replaced the earlier choice to forget on process death: SYSTEM-INFO-REPORT rule 1 and
 * COLLAPSIBLE-GROUP section 4 rule 7 require the expansion state to persist. A report whose groups
 * differ between launches is covered by the rule above - an unknown group simply reads as collapsed.
 */
@Singleton
class WearSectionExpansionStore @Inject constructor(
    private val remembered: WearSectionExpansionRepository
) {

    /** The memory-less form for previews and unit tests: choices last as long as the instance. */
    constructor() : this(ForgetfulSectionExpansion)

    // A snapshot map rather than a plain one: the composition that reads it must recompose on toggle.
    private val expanded = mutableStateMapOf<Pair<String, Int>, Boolean>()

    fun isExpanded(screenKey: String, id: Int): Boolean =
        expanded[screenKey to id] ?: remembered.isExpanded(screenKey, id)

    fun toggle(screenKey: String, id: Int) {
        val next = !isExpanded(screenKey, id)
        expanded[screenKey to id] = next
        remembered.setExpanded(screenKey, id, next)
    }

    fun clear(screenKey: String) {
        expanded.keys.filter { it.first == screenKey }.forEach { expanded.remove(it) }
        remembered.forget(screenKey)
    }
}

private object ForgetfulSectionExpansion : WearSectionExpansionRepository {
    override fun isExpanded(screenKey: String, id: Int): Boolean = false
    override fun setExpanded(screenKey: String, id: Int, expanded: Boolean) = Unit
    override fun forget(screenKey: String) = Unit
}

/**
 * The store as seen from composition. Null means no memory is available - a screen then behaves
 * exactly as it did before this feature, which is what unit tests and previews get.
 */
val LocalWearSectionExpansion = staticCompositionLocalOf<WearSectionExpansionStore?> { null }
