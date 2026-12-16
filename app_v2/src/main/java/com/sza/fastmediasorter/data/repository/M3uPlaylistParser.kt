package com.sza.fastmediasorter.data.repository

import java.net.URI
import javax.inject.Inject

/**
 * Parses simple/extended `.m3u` playlists into stream entries. A line that begins with `#EXT-X-`
 * means the body is an HLS manifest the player resolves directly, not a playlist to expand, so it returns
 * empty. The same text inside a title, an attribute or a URL does not count (USER-PLAYLIST 0.12 section 9),
 * and an entry URL ending `.m3u8` is an ordinary entry.
 *
 * USER-PLAYLIST 0.15 section 12: extracts quoted `#EXTINF` attributes (`group-title`, `tvg-id`) and
 * validates entry-scoped `#EXTVLCOPT:http-user-agent` / `#EXTVLCOPT:http-referrer` directives without
 * aborting the entry or leaking state across entries.
 */
class M3uPlaylistParser @Inject constructor() {

    fun parse(text: String): List<ParsedStreamEntry> {
        if (isHlsManifest(text)) return emptyList()

        val entries = mutableListOf<ParsedStreamEntry>()
        val pending = PendingEntryState()
        for (rawLine in text.removePrefix("\uFEFF").lineSequence()) {
            val trimmed = rawLine.trim()
            when {
                trimmed.isEmpty() -> Unit
                trimmed.startsWith(EXTINF_PREFIX, ignoreCase = true) -> applyExtinf(trimmed, pending)
                rawLine.trimStart(' ', '\t').startsWith(EXTVLCOPT_PREFIX, ignoreCase = true) ->
                    applyVlcOpt(rawLine.trimStart(' ', '\t'), pending)
                trimmed.startsWith("#") -> Unit
                else -> {
                    entries.add(pending.toEntry(url = trimmed, fallbackTitle = hostOf(trimmed)))
                    pending.clear()
                }
            }
        }
        return entries
    }

    internal fun isHlsManifest(text: String): Boolean =
        text.removePrefix("\uFEFF").lineSequence().any {
            it.trimStart().startsWith(HLS_TAG_PREFIX, ignoreCase = true)
        }

    /**
     * USER-PLAYLIST 0.11 section 8 item 2 & 0.15 section 12 item 1: the title starts after the first
     * comma outside double quotes, trimmed; `group-title` and `tvg-id` are read from quoted attributes
     * before that comma.
     */
    private fun applyExtinf(extinfLine: String, pending: PendingEntryState) {
        val (header, title) = splitExtinf(extinfLine)
        val (groupTitle, tvgId) = extractExtinfAttributes(header)
        pending.title = title
        pending.groupTitle = groupTitle
        pending.tvgId = tvgId
    }

    private fun splitExtinf(extinfLine: String): Pair<String, String?> {
        var quoted = false
        extinfLine.forEachIndexed { index, char ->
            if (char == '"') {
                quoted = !quoted
            } else if (char == ',' && !quoted) {
                val header = extinfLine.substring(EXTINF_PREFIX.length, index)
                val title = extinfLine.substring(index + 1).trim().takeIf { it.isNotEmpty() }
                return header to title
            }
        }
        return extinfLine.substring(EXTINF_PREFIX.length) to null
    }

    private fun extractExtinfAttributes(header: String): Pair<String?, String?> {
        var groupTitle: String? = null
        var tvgId: String? = null
        for (match in QUOTED_ATTRIBUTE_REGEX.findAll(header)) {
            val name = match.groupValues[ATTR_NAME_GROUP]
            val value = match.groupValues[ATTR_VALUE_GROUP].trim().takeIf { it.isNotEmpty() }
            when {
                name.equals(ATTR_GROUP_TITLE, ignoreCase = true) -> groupTitle = value
                name.equals(ATTR_TVG_ID, ignoreCase = true) -> tvgId = value
            }
        }
        return groupTitle to tvgId
    }

    /**
     * USER-PLAYLIST 0.15 section 12 item 2: only leading and trailing ASCII spaces are trimmed so
     * leading/trailing control chars (such as HTAB 0x09) remain visible to validation and are rejected.
     * Invalid values increment the ignored counter without overwriting an earlier valid directive.
     */
    private fun applyVlcOpt(vlcLine: String, pending: PendingEntryState) {
        val directive = vlcLine.substring(EXTVLCOPT_PREFIX.length)
        when {
            directive.startsWith(USER_AGENT_OPT_PREFIX, ignoreCase = true) -> {
                val value = directive.substring(USER_AGENT_OPT_PREFIX.length).trim(' ')
                if (isValidHeaderValue(value, MAX_USER_AGENT_LENGTH)) {
                    pending.httpUserAgent = value
                } else {
                    pending.ignoredHeaderCount++
                }
            }
            directive.startsWith(REFERRER_OPT_PREFIX, ignoreCase = true) -> {
                val value = directive.substring(REFERRER_OPT_PREFIX.length).trim(' ')
                if (isValidHeaderValue(value, MAX_REFERRER_LENGTH)) {
                    pending.httpReferrer = value
                } else {
                    pending.ignoredHeaderCount++
                }
            }
        }
    }

    private fun isValidHeaderValue(value: String, maxLength: Int): Boolean {
        if (value.isBlank() || value.length > maxLength) return false
        return value.none { ch -> ch.code < ASCII_PRINTABLE_MIN || ch.code == ASCII_DEL }
    }

    private fun hostOf(url: String): String {
        return runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotEmpty() } ?: url
    }

    private class PendingEntryState(
        var title: String? = null,
        var groupTitle: String? = null,
        var tvgId: String? = null,
        var httpUserAgent: String? = null,
        var httpReferrer: String? = null,
        var ignoredHeaderCount: Int = 0,
    ) {
        fun toEntry(url: String, fallbackTitle: String): ParsedStreamEntry = ParsedStreamEntry(
            url = url,
            title = title ?: fallbackTitle,
            groupTitle = groupTitle,
            tvgId = tvgId,
            httpUserAgent = httpUserAgent,
            httpReferrer = httpReferrer,
            ignoredHeaderCount = ignoredHeaderCount,
        )

        fun clear() {
            title = null
            groupTitle = null
            tvgId = null
            httpUserAgent = null
            httpReferrer = null
            ignoredHeaderCount = 0
        }
    }

    data class ParsedStreamEntry(
        val url: String,
        val title: String,
        val groupTitle: String? = null,
        val tvgId: String? = null,
        val httpUserAgent: String? = null,
        val httpReferrer: String? = null,
        val ignoredHeaderCount: Int = 0,
    )

    internal companion object {
        const val HLS_TAG_PREFIX = "#EXT-X-"
        const val EXTINF_PREFIX = "#EXTINF:"
        const val EXTVLCOPT_PREFIX = "#EXTVLCOPT:"
        const val USER_AGENT_OPT_PREFIX = "http-user-agent="
        const val REFERRER_OPT_PREFIX = "http-referrer="
        const val ATTR_GROUP_TITLE = "group-title"
        const val ATTR_TVG_ID = "tvg-id"
        const val ATTR_NAME_GROUP = 1
        const val ATTR_VALUE_GROUP = 2
        const val MAX_USER_AGENT_LENGTH = 1024
        const val MAX_REFERRER_LENGTH = 2048
        const val ASCII_PRINTABLE_MIN = 0x20
        const val ASCII_DEL = 0x7F
        val QUOTED_ATTRIBUTE_REGEX = Regex("(?:^|\\s)([A-Za-z][A-Za-z0-9_-]*)\\s*=\\s*\"([^\"]*)\"")
    }
}
