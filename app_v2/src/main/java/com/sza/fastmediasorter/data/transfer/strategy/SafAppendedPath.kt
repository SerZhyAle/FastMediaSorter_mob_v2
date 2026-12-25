package com.sza.fastmediasorter.data.transfer.strategy

private const val SCHEME_SEPARATOR = "://"

// Segment counts of a canonical address, the authority included.
private const val TREE_DOCUMENT_SEGMENTS = 5
private const val SHORT_FORM_SEGMENTS = 3

/**
 * Splits a `content://` address into the canonical document-tree URI and the display names appended
 * to it. Document ids are percent-encoded, so every literal `/` past the canonical part separates a
 * name. Names stay raw strings: parsing them as a URI would cut at `#` and `?`.
 */
internal fun splitAppendedSafPath(path: String): Pair<String, List<String>> {
    val schemeEnd = path.indexOf(SCHEME_SEPARATOR)
    if (schemeEnd < 0) return path to emptyList()
    val prefixLength = schemeEnd + SCHEME_SEPARATOR.length
    val segments = path.substring(prefixLength).split('/')
    val kind = segments.getOrNull(1)
    val isTreeDocument = kind == "tree" &&
        segments.size >= TREE_DOCUMENT_SEGMENTS &&
        segments[SHORT_FORM_SEGMENTS] == "document"
    val canonical = when {
        isTreeDocument -> TREE_DOCUMENT_SEGMENTS
        kind == "tree" || kind == "document" -> SHORT_FORM_SEGMENTS
        else -> segments.size
    }
    val base = if (segments.size <= canonical) {
        path
    } else {
        path.substring(0, prefixLength) + segments.take(canonical).joinToString("/")
    }
    return base to segments.drop(canonical).filter { it.isNotEmpty() }
}
