package com.sza.fastmediasorter.data.link.cookie

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpCookie

/**
 * S0176/S0182: Contract tests for the session-context host matching rules. Sticky-UA
 * piggybacks on the same exact-host and sibling-subdomain resolution as cookies.
 */
class LinkDownloadSessionContextTest {

    private lateinit var context: LinkDownloadSessionContext

    @Before
    fun setUp() {
        context = LinkDownloadSessionContext()
    }

    @Test
    fun exact_host_returns_cookies() {
        val cookies = listOf(HttpCookie("sessionid", "abc123"))
        context.set("instagram.com", cookies)
        assertEquals(cookies, context.cookiesFor("instagram.com"))
    }

    @Test
    fun www_session_matches_sibling_subdomain_requests() {
        // Q3 research result: www.instagram.com active session serves m.instagram.com requests
        // because cookiesFor() strips the "www." prefix and then checks suffix match.
        val cookies = listOf(HttpCookie("sessionid", "abc123"))
        context.set("www.instagram.com", cookies)
        assertEquals(cookies, context.cookiesFor("m.instagram.com"))
    }

    @Test
    fun no_match_for_unrelated_domain() {
        val cookies = listOf(HttpCookie("sessionid", "abc123"))
        context.set("instagram.com", cookies)
        assertNull(context.cookiesFor("tiktok.com"))
    }

    @Test
    fun exact_host_returns_user_agent() {
        context.set("instagram.com", emptyList(), "mobile-ua")
        assertEquals("mobile-ua", context.userAgentFor("instagram.com"))
    }

    @Test
    fun www_user_agent_matches_sibling_subdomain_requests() {
        context.set("www.instagram.com", emptyList(), "mobile-ua")
        assertEquals("mobile-ua", context.userAgentFor("m.instagram.com"))
    }

    @Test
    fun user_agent_returns_null_for_unrelated_domain() {
        context.set("instagram.com", emptyList(), "mobile-ua")
        assertNull(context.userAgentFor("tiktok.com"))
    }

    @Test
    fun vm_session_serves_www_and_cdn_hosts_of_the_same_registrable_domain() {
        val cookies = listOf(HttpCookie("sessionid", "tt-session"))
        context.set("vm.tiktok.com", cookies)

        assertEquals(cookies, context.cookiesFor("www.tiktok.com"))
        assertEquals(cookies, context.cookiesFor("v16-webapp-prime.tiktok.com"))
    }

    @Test
    fun registrable_domain_fallback_never_crosses_sites_and_skips_cookieless_sessions() {
        context.set("vm.tiktok.com", emptyList(), "ua", audioOnly = true, owner = Any())

        assertNull(context.cookiesFor("www.tiktok.com"))
        assertNull(context.userAgentFor("www.tiktok.com"))
        assertFalse(context.audioOnlyFor("www.tiktok.com"))
        assertNull(context.cookiesFor("www.instagram.com"))
    }

    @Test
    fun overlapping_runs_on_different_hosts_keep_each_others_cookies() {
        val runA = Any()
        val runB = Any()
        val cookiesA = listOf(HttpCookie("sessionid", "insta"))
        val cookiesB = listOf(HttpCookie("SID", "yt"))
        context.set("instagram.com", cookiesA, "ua-a", audioOnly = false, owner = runA)
        context.set("youtube.com", cookiesB, "ua-b", audioOnly = true, owner = runB)

        assertEquals(cookiesA, context.cookiesFor("instagram.com"))
        assertEquals(cookiesB, context.cookiesFor("youtube.com"))

        context.clear(runA)

        assertNull(context.cookiesFor("instagram.com"))
        assertEquals(cookiesB, context.cookiesFor("youtube.com"))
        assertEquals("ua-b", context.userAgentFor("youtube.com"))
        assertTrue(context.audioOnlyFor("youtube.com"))
    }

    @Test
    fun clear_removes_only_the_owning_run_on_the_same_host() {
        val runA = Any()
        val runB = Any()
        val cookiesA = listOf(HttpCookie("sessionid", "account-x"))
        val cookiesB = listOf(HttpCookie("sessionid", "account-y"))
        context.set("instagram.com", cookiesA, null, audioOnly = false, owner = runA)
        context.set("instagram.com", cookiesB, null, audioOnly = false, owner = runB)

        context.clear(runB)

        assertEquals(cookiesA, context.cookiesFor("instagram.com"))
        assertFalse(context.audioOnlyFor("instagram.com"))
    }

    @Test
    fun markSessionRefused_clears_active_cookies_and_places_same_session_on_cooldown() {
        var nowMs = 1_000_000L
        val timedContext = LinkDownloadSessionContext { nowMs }
        val staleCookies = listOf(HttpCookie("sessionid", "expired-tok"), HttpCookie("csrftoken", "csrf-1"))
        val run1 = Any()
        val run2 = Any()

        timedContext.set("instagram.com", staleCookies, "mobile-ua", audioOnly = false, owner = run1)
        assertTrue(timedContext.markSessionRefused("www.instagram.com"))

        // Refusal clears cookies immediately for downstream strategies in the same run.
        assertEquals(emptyList<HttpCookie>(), timedContext.cookiesFor("www.instagram.com"))
        assertTrue(timedContext.wasSessionRefused(run1))
        timedContext.clear(run1)

        // Next download with the same expired cookies is skipped without resending them.
        nowMs += 5_000L
        timedContext.set("instagram.com", staleCookies, "mobile-ua", audioOnly = false, owner = run2)
        assertEquals(emptyList<HttpCookie>(), timedContext.cookiesFor("www.instagram.com"))
        assertTrue(timedContext.wasSessionRefused(run2))
        assertEquals("mobile-ua", timedContext.userAgentFor("www.instagram.com"))
    }

    @Test
    fun refused_session_cooldown_applies_across_subdomains_and_cookie_order() {
        var nowMs = 2_000_000L
        val timedContext = LinkDownloadSessionContext { nowMs }
        val c1 = HttpCookie("sessionid", "expired-tok")
        val c2 = HttpCookie("ds_user_id", "42")
        val run1 = Any()
        val run2 = Any()

        timedContext.set("www.instagram.com", listOf(c1, c2), null, audioOnly = false, owner = run1)
        assertTrue(timedContext.markSessionRefused("www.instagram.com"))
        timedContext.clear(run1)

        nowMs += 1_000L
        timedContext.set("m.instagram.com", listOf(c2, c1), null, audioOnly = false, owner = run2)
        assertEquals(emptyList<HttpCookie>(), timedContext.cookiesFor("instagram.com"))
        assertTrue(timedContext.wasSessionRefused(run2))
    }

    @Test
    fun relogin_or_different_account_bypasses_refused_session_cooldown_immediately() {
        var nowMs = 3_000_000L
        val timedContext = LinkDownloadSessionContext { nowMs }
        val expiredCookies = listOf(HttpCookie("sessionid", "expired-tok"))
        val freshCookies = listOf(HttpCookie("sessionid", "fresh-tok"))
        val run1 = Any()
        val run2 = Any()

        timedContext.set("instagram.com", expiredCookies, null, audioOnly = false, owner = run1)
        assertTrue(timedContext.markSessionRefused("www.instagram.com"))
        timedContext.clear(run1)

        nowMs += 1_000L
        timedContext.set("instagram.com", freshCookies, null, audioOnly = false, owner = run2)
        assertEquals(freshCookies, timedContext.cookiesFor("www.instagram.com"))
        assertFalse(timedContext.wasSessionRefused(run2))
    }

    @Test
    fun refused_session_cooldown_expires_after_ttl() {
        var nowMs = 4_000_000L
        val timedContext = LinkDownloadSessionContext { nowMs }
        val cookies = listOf(HttpCookie("sessionid", "transient-401-tok"))
        val run1 = Any()
        val run2 = Any()

        timedContext.set("instagram.com", cookies, null, audioOnly = false, owner = run1)
        assertTrue(timedContext.markSessionRefused("www.instagram.com"))
        timedContext.clear(run1)

        nowMs += LinkDownloadSessionContext.REFUSED_SESSION_COOLDOWN_MS
        timedContext.set("instagram.com", cookies, null, audioOnly = false, owner = run2)
        assertEquals(cookies, timedContext.cookiesFor("www.instagram.com"))
        assertFalse(timedContext.wasSessionRefused(run2))
    }

    @Test
    fun markSessionRefused_without_active_session_returns_false() {
        assertFalse(context.markSessionRefused("www.instagram.com"))
    }
}
