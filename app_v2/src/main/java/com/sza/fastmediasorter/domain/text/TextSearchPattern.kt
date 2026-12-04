package com.sza.fastmediasorter.domain.text

import timber.log.Timber
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/** How a typed query is read; both modes are off for an ordinary literal find. */
data class TextSearchOptions(val regex: Boolean = false, val wholeWord: Boolean = false)

/** Compiles what the user typed into the pattern the paged search runs. */
object TextSearchPattern {
    private const val WORD_CHAR = "[\\p{L}\\p{N}_]"
    private const val FLAGS = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or Pattern.MULTILINE

    /** @return null when [query] is not a valid regular expression. */
    fun compile(query: String, options: TextSearchOptions): Pattern? {
        val body = if (options.regex) query else Pattern.quote(query)
        return try {
            // Compiled alone first: the word guard's own group would otherwise balance a stray parenthesis.
            val plain = Pattern.compile(body, FLAGS)
            if (options.wholeWord) Pattern.compile("(?<!$WORD_CHAR)(?:$body)(?!$WORD_CHAR)", FLAGS) else plain
        } catch (e: PatternSyntaxException) {
            Timber.d(e, "Search pattern rejected")
            null
        }
    }
}
