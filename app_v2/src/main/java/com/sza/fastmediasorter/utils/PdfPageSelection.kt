package com.sza.fastmediasorter.utils

/** Parses a one-based page list such as `1-3, 5` for the selected-pages export. */
object PdfPageSelection {
    private val PART = Regex("""(\d+)(?:\s*-\s*(\d+))?""")

    /** Zero-based indexes, ascending and distinct; null when any part names no page of the document. */
    fun parse(input: String, pageCount: Int): List<Int>? {
        val pages = sortedSetOf<Int>()
        val valid = input.split(',').all { addPart(it.trim(), pageCount, pages) }
        return if (valid && pages.isNotEmpty()) pages.toList() else null
    }

    private fun addPart(part: String, pageCount: Int, pages: MutableSet<Int>): Boolean {
        val range = pageRange(part)?.takeIf { it.first >= 1 && it.last <= pageCount } ?: return false
        for (page in range) pages.add(page - 1)
        return true
    }

    /** The one-based pages one list part spells out; null for a malformed or reversed part. */
    private fun pageRange(part: String): IntRange? {
        val groups = PART.matchEntire(part)?.groupValues
        val first = groups?.get(1)?.toIntOrNull()
        val last = groups?.get(2)?.ifEmpty { groups[1] }?.toIntOrNull()
        return if (first != null && last != null && first <= last) first..last else null
    }
}
