package com.sza.fastmediasorter.ui.share.helpers

import android.content.Intent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** S5123: the text half of a share - read once, kept distinct from the links and files beside it. */
object SharedPayloadText {

    private const val MAX_SENDER_CHARS = 30
    private const val MAX_SUBJECT_CHARS = 20
    private const val SEPARATOR_CHARS = ".,;:!?()[]{}<>\"'-|«»“”"
    private val UNSAFE_SENDER_CHARS = Regex("[^a-zA-Z0-9_\\-]")
    private val WHITESPACE_RUN = Regex("\\s+")

    /** `EXTRA_TEXT` as one string; a multiple share may carry a list of them. */
    fun read(intent: Intent): String? {
        val listed = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)
        } else {
            null
        }
        val text = listed?.filterNotNull()?.joinToString("\n")
            ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        return text?.takeIf { it.isNotBlank() }
    }

    /** What [text] says besides [links]; null when only links and separators are there. */
    fun besidesLinks(text: String?, links: List<String>): String? {
        // Longest first, so a link that prefixes another does not leave its tail behind as "text".
        val rest = links.sortedByDescending { it.length }
            .fold(text.orEmpty()) { remaining, link -> remaining.replace(link, " ") }
            .replace(WHITESPACE_RUN, " ")
            .trim()
        return rest.takeIf { remainder -> remainder.any { !it.isWhitespace() && it !in SEPARATOR_CHARS } }
    }

    fun fileName(referrerHost: String?, subject: String?, at: Date = Date()): String {
        val rawSender = referrerHost?.replace(".", "_")
            ?: subject?.take(MAX_SUBJECT_CHARS)
            ?: "SharedText"
        val sender = rawSender.replace(UNSAFE_SENDER_CHARS, "_").take(MAX_SENDER_CHARS)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(at)
        return "${sender}_$timestamp.txt"
    }
}
