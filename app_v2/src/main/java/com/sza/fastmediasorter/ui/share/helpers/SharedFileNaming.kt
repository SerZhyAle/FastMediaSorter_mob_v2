package com.sza.fastmediasorter.ui.share.helpers

/**
 * S5123: SYSTEM-SHARING rule 4 - a provider display name is untrusted input that is about to become a
 * path segment, so it is reduced to one plain file name before it touches the file system.
 */
object SharedFileNaming {

    // Most file systems refuse a name over 255 bytes; the margin leaves room for a collision number.
    private const val MAX_NAME_BYTES = 200
    private const val MAX_EXTENSION_CHARS = 16
    private const val SURROGATE_PAIR_CHARS = 2
    private const val RESERVED_CHARS = "\\/:*?\"<>|"

    // Direction overrides can make "gpj.exe" read as "exe.jpg" in the destination list.
    private val BIDI_CONTROLS: List<Char> =
        ('‪'..'‮') + ('⁦'..'⁩') + listOf('‎', '‏')

    /** One file name made of [raw], or [fallback] when nothing usable is left. */
    fun sanitize(raw: String?, fallback: String): String {
        val leaf = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        val cleaned = buildString {
            leaf.forEach { char ->
                if (!char.isISOControl() && char !in BIDI_CONTROLS) {
                    append(if (char in RESERVED_CHARS) '_' else char)
                }
            }
        }
        // Leading dots go too: "..", and a shared ".nomedia" that would hide a destination folder.
        val trimmed = cleaned.trim().trim('.').trim()
        return truncate(trimmed).ifBlank { fallback }
    }

    /** The first of `name`, `name (1)`, `name (2)`.. for which [isTaken] answers false. */
    fun unique(name: String, isTaken: (String) -> Boolean): String {
        if (!isTaken(name)) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val suffix = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (isTaken("$stem ($index)$suffix")) index++
        return "$stem ($index)$suffix"
    }

    private fun truncate(name: String): String {
        if (name.utf8Size() <= MAX_NAME_BYTES) return name
        val extension = name.substringAfterLast('.', "").takeIf { it.length in 1..MAX_EXTENSION_CHARS }
        val suffix = extension?.let { ".$it" }.orEmpty()
        var stem = name.removeSuffix(suffix)
        while (stem.isNotEmpty() && (stem + suffix).utf8Size() > MAX_NAME_BYTES) {
            val endsWithPair = stem.last().isLowSurrogate()
            stem = stem.dropLast(if (endsWithPair) SURROGATE_PAIR_CHARS else 1)
        }
        return stem + suffix
    }

    private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size
}
