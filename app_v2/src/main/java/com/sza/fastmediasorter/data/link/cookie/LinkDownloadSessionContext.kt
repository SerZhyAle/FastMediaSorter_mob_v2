package com.sza.fastmediasorter.data.link.cookie

import timber.log.Timber
import java.net.HttpCookie
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Holds the cookies + UA selected for each running link-download pipeline.
 * This lets one download use the exact chosen account without mutating global state.
 *
 * S0182: also carries the User-Agent captured at login time so yt-dlp/OkHttp can
 * replay it on every downstream request, keeping the same sessionid + UA pair
 * the way the server originally saw it.
 *
 * S3843: WorkManager runs several link downloads at once, so a single shared slot let
 * one run overwrite or clear another run's cookies mid-download. Each run registers its
 * session under its own owner key and clears only that entry; a lookup picks the most
 * recently registered session whose host matches the request.
 */
@Singleton
class LinkDownloadSessionContext internal constructor(
    private val clockMillis: () -> Long,
) {

    @Inject
    constructor() : this(System::currentTimeMillis)

    private data class Active(
        val owner: Any,
        val host: String,
        val cookies: List<HttpCookie>,
        val userAgent: String?,
        val audioOnly: Boolean = false,
        val serverDeleted: Set<String> = emptySet(),
        val sessionRefused: Boolean = false,
        val initialRefusedKey: String? = null,
    )

    /** What one response's Set-Cookie list did to the running session; names only, never values. */
    data class CookieMerge(
        val added: List<String> = emptyList(),
        val replaced: List<String> = emptyList(),
        val deleted: List<String> = emptyList(),
    ) {
        val changed: Boolean get() = added.isNotEmpty() || replaced.isNotEmpty() || deleted.isNotEmpty()
    }

    private val lock = Any()
    private val sessions = ArrayList<Active>()
    private val refusedSessions = HashMap<String, Long>()

    @Deprecated("Use set(host, cookies, userAgent)", level = DeprecationLevel.WARNING)
    fun set(host: String, cookies: List<HttpCookie>) {
        set(host, cookies, null, audioOnly = false, owner = SHARED_OWNER)
    }

    fun set(host: String, cookies: List<HttpCookie>, userAgent: String?) {
        set(host, cookies, userAgent, audioOnly = false, owner = SHARED_OWNER)
    }

    fun set(host: String, cookies: List<HttpCookie>, userAgent: String?, audioOnly: Boolean, owner: Any) {
        val nowMillis = clockMillis()
        val refusedKey = refusedSessionKey(host, cookies)
        var skippedCooldownRemainingMs: Long? = null
        synchronized(lock) {
            sessions.removeAll { it.owner === owner }
            val remainingMs = refusedKey?.let { cooldownRemainingMsLocked(it, nowMillis) }
            if (remainingMs != null) {
                skippedCooldownRemainingMs = remainingMs
                sessions.add(
                    Active(
                        owner = owner,
                        host = host,
                        cookies = emptyList(),
                        userAgent = userAgent,
                        audioOnly = audioOnly,
                        sessionRefused = true,
                        initialRefusedKey = refusedKey,
                    ),
                )
            } else {
                sessions.add(
                    Active(
                        owner = owner,
                        host = host,
                        cookies = cookies,
                        userAgent = userAgent,
                        audioOnly = audioOnly,
                        initialRefusedKey = refusedKey,
                    ),
                )
            }
        }
        skippedCooldownRemainingMs?.let { remaining ->
            Timber.i(
                "LinkDownloadSessionContext: skipping refused cookie session host=%s cooldownRemainingMs=%d",
                host,
                remaining,
            )
        }
    }

    fun cookiesFor(requestHost: String): List<HttpCookie>? =
        (matching(requestHost) ?: matchingRegistrableDomain(requestHost))?.cookies

    /**
     * S4549: a session saved under `vm.tiktok.com` must still serve `www.tiktok.com` and the CDN hosts the
     * extractors follow; the subdomain rule above only reaches downwards from the saved host, so without this
     * the jar fell through to "first account of the domain", which can be a different (sessionless) login.
     * Cookies only: the pinned UA and the audio-only hint stay bound to the host the run started from.
     */
    private fun matchingRegistrableDomain(requestHost: String): Active? {
        val registrable = registrableDomainOrNull(requestHost) ?: return null
        val snapshot = synchronized(lock) { sessions.toList() }
        return snapshot.lastOrNull {
            (it.cookies.isNotEmpty() || it.sessionRefused) && registrableDomainOrNull(it.host) == registrable
        }
    }

    /** S0182: returns the pinned User-Agent for the matching session, or null if unset. */
    fun userAgentFor(requestHost: String): String? = matching(requestHost)?.userAgent

    /** S0190: returns `true` when the matching session is bound to an audio-only request (e.g. YouTube Music). */
    fun audioOnlyFor(requestHost: String): Boolean = matching(requestHost)?.audioOnly == true

    fun clear(owner: Any) {
        synchronized(lock) {
            sessions.removeAll { it.owner === owner }
        }
    }

    /**
     * Places the matching active session's cookie set on a per-site cooldown after an explicit
     * server refusal (such as HTTP 401 on an expired Instagram sessionid) and clears its in-memory
     * cookies for the rest of this run so downstream strategies do not resend them. A fresh
     * re-login changes the cookie fingerprint and bypasses the cooldown immediately.
     */
    fun markSessionRefused(requestHost: String): Boolean {
        val nowMillis = clockMillis()
        var markedHost: String? = null
        synchronized(lock) {
            pruneExpiredCooldownsLocked(nowMillis)
            val index = matchingIndexLocked(requestHost)
            if (index < 0) return false
            val active = sessions[index]
            val key = active.initialRefusedKey ?: refusedSessionKey(active.host, active.cookies)
            if (key != null) {
                refusedSessions[key] = nowMillis + REFUSED_SESSION_COOLDOWN_MS
            }
            sessions[index] = active.copy(cookies = emptyList(), sessionRefused = true)
            markedHost = active.host
        }
        Timber.i(
            "LinkDownloadSessionContext: marked cookie session refused host=%s cooldownMs=%d",
            markedHost ?: requestHost,
            REFUSED_SESSION_COOLDOWN_MS,
        )
        return true
    }

    /**
     * Returns `true` when [owner]'s cookie session was refused by the server during this run or
     * was already on cooldown from an earlier refusal, so a media-less outcome can surface a
     * re-login prompt instead of looking like an empty public page.
     */
    fun wasSessionRefused(owner: Any): Boolean = synchronized(lock) {
        sessions.lastOrNull { it.owner === owner }?.sessionRefused == true
    }

    /**
     * S4509: folds the Set-Cookie values of one redirect chain into the session that served the request,
     * so a server that rotates a cookie and redirects never gets the stale value back on the next hop.
     * The same session [matching] picks for the request is the one updated. The change is in-memory
     * only: the encrypted store is untouched and the merged copy dies with [clear]. A received cookie
     * that is already expired deletes the cookie it names, and the deletion is remembered for
     * [serverDeletedCookies]. The returned merge is empty when nothing changed or no session matched.
     */
    fun mergeResponseCookies(requestHost: String, received: List<HttpCookie>): CookieMerge {
        if (received.isEmpty()) return CookieMerge()
        return synchronized(lock) {
            val index = sessions.indexOfLast { hostMatches(requestHost, it.host) }
            val active = sessions.getOrNull(index) ?: return@synchronized CookieMerge()
            val merged = active.cookies.toMutableList()
            val outcome = applyReceived(merged, received)
            if (outcome.changed) {
                sessions[index] = active.copy(cookies = merged, serverDeleted = active.serverDeleted + outcome.deleted)
            }
            outcome
        }
    }

    /**
     * S4509: names of the session cookies a server deleted during [owner]'s run. A login wall that
     * revokes the session answers with an expired Set-Cookie and then serves only the preview, so
     * the caller needs this to tell a revoked session from a post that simply has no media.
     */
    fun serverDeletedCookies(owner: Any): Set<String> = synchronized(lock) {
        sessions.lastOrNull { it.owner === owner }?.serverDeleted.orEmpty()
    }

    private fun applyReceived(merged: MutableList<HttpCookie>, received: List<HttpCookie>): CookieMerge {
        val added = ArrayList<String>()
        val replaced = ArrayList<String>()
        val deleted = ArrayList<String>()
        for (cookie in received) {
            val existing = merged.indexOfFirst { it.name == cookie.name && pathOf(it) == pathOf(cookie) }
            when {
                cookie.hasExpired() -> if (existing >= 0) {
                    merged.removeAt(existing)
                    deleted += cookie.name
                }
                existing < 0 -> {
                    merged.add(cookie)
                    added += cookie.name
                }
                merged[existing].value != cookie.value -> {
                    merged[existing] = cookie
                    replaced += cookie.name
                }
            }
        }
        return CookieMerge(added, replaced, deleted)
    }

    private fun matchingIndexLocked(requestHost: String): Int {
        val direct = sessions.indexOfLast { hostMatches(requestHost, it.host) }
        val registrable = if (direct < 0) registrableDomainOrNull(requestHost) else null
        return when {
            direct >= 0 -> direct
            registrable == null -> -1
            else -> sessions.indexOfLast {
                (it.cookies.isNotEmpty() || it.initialRefusedKey != null) &&
                    registrableDomainOrNull(it.host) == registrable
            }
        }
    }

    private fun cooldownRemainingMsLocked(key: String, nowMillis: Long): Long? {
        val expiresAt = refusedSessions[key]
        return when {
            expiresAt == null -> null
            nowMillis >= expiresAt -> {
                refusedSessions.remove(key)
                null
            }
            else -> expiresAt - nowMillis
        }
    }

    private fun pruneExpiredCooldownsLocked(nowMillis: Long) {
        refusedSessions.entries.removeIf { it.value <= nowMillis }
    }

    private fun refusedSessionKey(host: String, cookies: List<HttpCookie>): String? {
        val site = if (cookies.isNotEmpty()) {
            registrableDomainOrNull(host) ?: host.lowercase().removePrefix("www.")
        } else {
            ""
        }
        return if (site.isBlank()) {
            null
        } else {
            val digest = MessageDigest.getInstance(FINGERPRINT_ALGORITHM)
            cookies
                .map { cookie ->
                    val domain = cookie.domain?.lowercase().orEmpty()
                    val path = pathOf(cookie)
                    val value = cookie.value.orEmpty()
                    "${cookie.name}$FIELD_SEPARATOR$value$FIELD_SEPARATOR$domain$FIELD_SEPARATOR$path"
                }
                .sorted()
                .forEach { entry ->
                    digest.update(entry.toByteArray(Charsets.UTF_8))
                    digest.update(ENTRY_SEPARATOR)
                }
            "$site|${toHex(digest.digest())}"
        }
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * HEX_CHARS_PER_BYTE)
        for (i in bytes.indices) {
            val unsigned = bytes[i].toInt() and BYTE_MASK
            val offset = i * HEX_CHARS_PER_BYTE
            hex[offset] = HEX_DIGITS[unsigned ushr NIBBLE_BITS]
            hex[offset + 1] = HEX_DIGITS[unsigned and NIBBLE_MASK]
        }
        return String(hex)
    }

    private fun pathOf(cookie: HttpCookie): String = cookie.path ?: "/"

    private fun matching(requestHost: String): Active? = synchronized(lock) {
        sessions.lastOrNull { hostMatches(requestHost, it.host) }
    }

    private fun hostMatches(requestHost: String, activeHost: String): Boolean {
        val normalized = requestHost.lowercase().removePrefix("www.")
        val activeNormalized = activeHost.lowercase().removePrefix("www.")
        return normalized == activeNormalized || normalized.endsWith(".$activeNormalized")
    }

    companion object {
        private val SHARED_OWNER = Any()
        private const val FINGERPRINT_ALGORITHM = "SHA-256"
        private const val FIELD_SEPARATOR = '\u0000'
        private const val ENTRY_SEPARATOR: Byte = 0x0A
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val HEX_CHARS_PER_BYTE = 2
        private const val BYTE_MASK = 0xFF
        private const val NIBBLE_BITS = 4
        private const val NIBBLE_MASK = 0x0F
        private const val REFUSED_SESSION_COOLDOWN_MINUTES = 30L
        internal val REFUSED_SESSION_COOLDOWN_MS = TimeUnit.MINUTES.toMillis(REFUSED_SESSION_COOLDOWN_MINUTES)
    }
}
