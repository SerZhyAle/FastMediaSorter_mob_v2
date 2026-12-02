package com.sza.fastmediasorter.domain.model.launcher

import kotlin.random.Random

/**
 * S4976: the background colour of a category group on the all-apps screen.
 *
 * Stored by [key], never as a colour value: the drawn tone comes from day and night resources, so it
 * follows the theme, and a key survives a palette retune. A key is never reused for another hue,
 * because restored backups and other devices still carry it.
 */
enum class AppCategoryColor(val key: String) {
    GREEN("green"),
    PURPLE("purple"),
    ORANGE("orange"),
    RED("red"),
    PINK("pink"),
    BLUE_GREY("blue_grey"),
    TEAL("teal"),
    BLUE("blue"),
    AMBER("amber"),
    LIGHT_BLUE("light_blue"),
    INDIGO("indigo"),
    LIME("lime"),
    BROWN("brown"),
    ;

    companion object {
        private val byKey = entries.associateBy { it.key }

        /** An absent or unknown key means "not assigned yet", so the category gets a colour again. */
        fun fromKey(key: String?): AppCategoryColor? = key?.let(byKey::get)

        /**
         * Fixed per publisher category, so the same group looks the same on every device of one user.
         * The integers mirror `ApplicationInfo.CATEGORY_*`.
         */
        fun forSystemCategory(systemCategory: Int?): AppCategoryColor? = when (systemCategory) {
            CATEGORY_GAME -> PURPLE
            CATEGORY_AUDIO -> ORANGE
            CATEGORY_VIDEO -> RED
            CATEGORY_IMAGE -> PINK
            CATEGORY_SOCIAL -> GREEN
            CATEGORY_NEWS -> BLUE_GREY
            CATEGORY_MAPS -> TEAL
            CATEGORY_PRODUCTIVITY -> BLUE
            CATEGORY_ACCESSIBILITY -> AMBER
            else -> null
        }

        /** Prefers a colour no other group shows yet; once all are taken any colour may repeat. */
        fun pickRandom(used: Collection<AppCategoryColor>, random: Random = Random.Default): AppCategoryColor {
            val free = entries.filter { it !in used }
            return free.ifEmpty { entries }.random(random)
        }

        private const val CATEGORY_GAME = 0
        private const val CATEGORY_AUDIO = 1
        private const val CATEGORY_VIDEO = 2
        private const val CATEGORY_IMAGE = 3
        private const val CATEGORY_SOCIAL = 4
        private const val CATEGORY_NEWS = 5
        private const val CATEGORY_MAPS = 6
        private const val CATEGORY_PRODUCTIVITY = 7
        private const val CATEGORY_ACCESSIBILITY = 8
    }
}
