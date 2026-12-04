package com.sza.fastmediasorter.data.util

import java.util.Locale

/**
 * USER-PLAYLIST 0.14 section 11: the private comparison value of the playlist import. The text is split by
 * hand because a URI parser may reject or rewrite the raw components the key must keep. It is separate from
 * [StreamUrlNormalizer], whose output files pins and quality memory and therefore may not change.
 */
object PlaylistDuplicateKey {

    fun of(url: String): String {
        val trimmed = url.trim()
        return ADDRESS.matchEntire(trimmed)?.let(::keyOf) ?: trimmed
    }

    private fun keyOf(match: MatchResult): String {
        val parts = match.groupValues.drop(1).iterator()
        val scheme = parts.next().lowercase(Locale.ROOT)
        val userInfo = parts.next()
        val host = parts.next().lowercase(Locale.ROOT)
        val rawPort = parts.next()
        val rest = parts.next()
        val port = if (rawPort == DEFAULT_PORTS[scheme]) "" else rawPort
        // Only the web schemes treat an empty path and the origin slash as one address.
        val path = if (scheme in WEB_SCHEMES && !rest.startsWith("/")) "/$rest" else rest
        return "$scheme://$userInfo$host$port$path"
    }

    // Groups: scheme, userinfo with its "@", host or bracketed IPv6 literal, port with its ":", the rest.
    private val ADDRESS = Regex(
        """([A-Za-z][A-Za-z0-9+.\-]*)://((?:[^/?#]*@)?)(\[[^\]/?#]*]|[^/?#:@\[\]]+)((?::[^/?#]*)?)([/?#].*|)"""
    )
    private val DEFAULT_PORTS = mapOf("http" to ":80", "https" to ":443", "rtsp" to ":554")
    private val WEB_SCHEMES = setOf("http", "https")
}
