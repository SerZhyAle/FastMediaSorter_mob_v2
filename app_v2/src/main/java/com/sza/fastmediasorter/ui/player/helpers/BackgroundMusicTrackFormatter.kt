package com.sza.fastmediasorter.ui.player.helpers

/**
 * Normalizes background-music track labels shown in the player overlay.
 *
 * Collapses duplicate hyphen separators (for example "Aries - - Exhibit S" -> "Aries - Exhibit S")
 * and repeated whitespace before adding the musical-note prefix.
 */
object BackgroundMusicTrackFormatter {

    private val DUPLICATE_HYPHEN_REGEX = Regex("""\s*-(?:\s*-)+\s*""")
    private val MULTIPLE_SPACES_REGEX = Regex("""\s{2,}""")
    private const val NOTE_PREFIX = "\u266A "
    private const val PAUSED_PREFIX = "\u23F8 "

    fun normalizeTrackName(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val collapsedHyphens = DUPLICATE_HYPHEN_REGEX.replace(trimmed, " - ")
        return MULTIPLE_SPACES_REGEX.replace(collapsedHyphens, " ").trim()
    }

    fun formatTrackLabel(raw: String?, isPaused: Boolean = false): String {
        val normalized = normalizeTrackName(raw)
        if (normalized.isEmpty()) return ""
        val prefix = if (isPaused) PAUSED_PREFIX else NOTE_PREFIX
        return "$prefix$normalized"
    }
}
