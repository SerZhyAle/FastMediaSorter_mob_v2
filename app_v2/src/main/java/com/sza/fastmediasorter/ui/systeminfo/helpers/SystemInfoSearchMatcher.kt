package com.sza.fastmediasorter.ui.systeminfo.helpers

/** Matches a search query against report text ignoring case and hyphens, so "wifi" finds "Wi-Fi". */
object SystemInfoSearchMatcher {

    // ASCII hyphen-minus, the U+2010..U+2013 hyphens and dashes (translations use them), and the minus sign.
    private val HYPHENS = Regex("[-\\u2010-\\u2013\\u2212]")

    fun matches(query: String, vararg texts: String): Boolean {
        val needle = query.withoutHyphens()
        // A query made of hyphens only would fold to nothing and match every row.
        if (needle.isEmpty()) return texts.any { it.contains(query) }
        return texts.any { it.withoutHyphens().contains(needle, ignoreCase = true) }
    }

    private fun String.withoutHyphens(): String = replace(HYPHENS, "")
}
