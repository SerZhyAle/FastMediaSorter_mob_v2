package com.sza.fastmediasorter.domain.usecase.link

import com.sza.fastmediasorter.data.link.LinkDownloadWriter
import com.sza.fastmediasorter.data.link.LinkUrlCanonicalizer
import com.sza.fastmediasorter.data.link.cookie.EncryptedCookieStore
import com.sza.fastmediasorter.data.link.cookie.LinkDownloadSessionContext
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.repository.AuthSessionRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.link.streaming.StreamingPipeline
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.net.HttpCookie
import java.time.Instant

/**
 * S0176: Focused coordinator tests for eTLD+1 session-host resolution and markLastUsed
 * bookkeeping. S0182 extends the same slice with pinned User-Agent propagation into the
 * per-run session context. Tests go through the public [LinkAutoDownloadCoordinator.handle]
 * API and observe side effects on [LinkDownloadSessionContext] and [AuthSessionRepository].
 */
class LinkAutoDownloadCoordinatorTest {

    private val pinnedUa = "mobile-ua"

    private val settingsRepository: SettingsRepository = mockk()
    private val registry: LinkExtractionRegistry = mockk()
    private val writer: LinkDownloadWriter = mockk()
    private val streamingPipeline: StreamingPipeline = mockk()
    private val authSessionRepository: AuthSessionRepository = mockk(relaxed = true)
    private val sessionContext: LinkDownloadSessionContext = mockk(relaxed = true)
    private val cookieStore: EncryptedCookieStore = mockk()
    private val contract = YtMusicAudioOnlyContract()

    private val noOpCallbacks = object : LinkAutoDownloadCoordinator.Callbacks {
        override fun onProgress(state: LinkAutoDownloadCoordinator.ProgressState) = Unit
    }

    private lateinit var coordinator: LinkAutoDownloadCoordinator

    @Before
    fun setUp() {
        every { settingsRepository.getSettings() } returns flowOf(AppSettings())
        every { registry.ordered() } returns emptyList()
        coordinator = LinkAutoDownloadCoordinator(
            settingsRepository = settingsRepository,
            registry = registry,
            writer = writer,
            streamingPipeline = streamingPipeline,
            authSessionRepository = authSessionRepository,
            sessionContext = sessionContext,
            cookieStore = cookieStore,
            urlCanonicalizer = LinkUrlCanonicalizer(),
            contract = contract,
            pacers = emptySet(),
        )
    }

    @Test
    fun exact_match_precedes_registrable_fallback() = runTest {
        val cookies = listOf(HttpCookie("sessionid", "exactcookie"))
        val candidateEntry = EncryptedCookieStore.AccountEntry(
            accountId = "acc1", displayName = "Test",
            savedAt = Instant.now(), lastUsedAt = null, cookieCount = 3,
        )
        // Exact host has cookies - must win without reaching listAllAccounts.
        every { cookieStore.loadForHostAccountOrBest("instagram.com", "acc1") } returns cookies
        every { cookieStore.loadUserAgentForAccount("instagram.com", "acc1") } returns pinnedUa
        every { cookieStore.listAllAccounts() } returns listOf("www.instagram.com" to candidateEntry)

        coordinator.handle("https://instagram.com/p/test", noOpCallbacks, "acc1")

        // sessionContext set with exact host, not any eTLD+1 fallback host.
        verify { sessionContext.set("instagram.com", cookies, pinnedUa, false, any()) }
    }

    @Test
    fun registrable_fallback_binds_persisted_base_host() = runTest {
        val cookies = listOf(HttpCookie("sessionid", "basecookie"))
        val baseEntry = EncryptedCookieStore.AccountEntry(
            accountId = "acc1", displayName = "Test",
            savedAt = Instant.now(), lastUsedAt = null, cookieCount = 5,
        )
        // Exact www-host has no cookies.
        every { cookieStore.loadForHostAccountOrBest("www.instagram.com", "acc1") } returns emptyList()
        // eTLD+1 fallback finds the base-domain stored account.
        every { cookieStore.listAllAccounts() } returns listOf("instagram.com" to baseEntry)
        // Cookies loaded from the resolved stored host.
        every { cookieStore.loadForHostAccountOrBest("instagram.com", "acc1") } returns cookies
        every { cookieStore.loadUserAgentForAccount("instagram.com", "acc1") } returns pinnedUa

        coordinator.handle("https://www.instagram.com/p/test", noOpCallbacks, "acc1")

        // sessionContext must receive the resolved stored host, not the original URL host.
        verify { sessionContext.set("instagram.com", cookies, pinnedUa, false, any()) }
    }

    @Test
    fun successful_account_bound_download_marks_last_used_for_matched_host() = runTest {
        val cookies = listOf(HttpCookie("sessionid", "basecookie"))
        val baseEntry = EncryptedCookieStore.AccountEntry(
            accountId = "acc1", displayName = "Test",
            savedAt = Instant.now(), lastUsedAt = null, cookieCount = 5,
        )
        val strategy = mockk<UrlExtractionStrategy>()
        val streamBody = mockk<InputStream>(relaxed = true)
        // eTLD+1 fallback resolves "instagram.com" for request host "www.instagram.com".
        every { cookieStore.loadForHostAccountOrBest("www.instagram.com", "acc1") } returns emptyList()
        every { cookieStore.listAllAccounts() } returns listOf("instagram.com" to baseEntry)
        every { cookieStore.loadForHostAccountOrBest("instagram.com", "acc1") } returns cookies
        every { cookieStore.loadUserAgentForAccount("instagram.com", "acc1") } returns pinnedUa
        // Strategy pipeline returns a downloadable stream.
        every { strategy.id } returns "direct"
        every { registry.ordered() } returns listOf(strategy)
        coEvery { strategy.probe(any()) } returns ProbeResult.Applicable(
            tentativeMime = "video/mp4", tentativeSizeBytes = 1000L,
        )
        coEvery { strategy.open(any(), any()) } returns OpenResult.Stream(
            body = streamBody,
            contentLength = 1000L,
            mime = "video/mp4",
            fileName = "test.mp4",
            close = {},
        )
        coEvery { writer.writeFromStream(any(), any(), any(), any(), any()) } returns
            LinkDownloadWriter.WriteResult.Saved(
                resourceLabel = "Downloads",
                fileName = "test.mp4",
                destinationUri = null,
            )

        coordinator.handle("https://www.instagram.com/p/test", noOpCallbacks, "acc1")

        verify { sessionContext.set("instagram.com", cookies, pinnedUa, false, any()) }
        // markLastUsed must use the resolved stored host, not the original URL host.
        coVerify { authSessionRepository.markLastUsed("instagram.com", "acc1") }
    }

    @Test
    fun youtube_community_post_short_circuits_before_session_or_strategy_work() = runTest {
        val result = coordinator.handle(
            "https://m.youtube.com/post/UgkxExampleCommunityPost?feature=share",
            noOpCallbacks,
            null,
        )

        assert(result == LinkAutoDownloadCoordinator.Result.Failed.UnsupportedYouTubeCommunityPost) {
            "Expected UnsupportedYouTubeCommunityPost, got: $result"
        }
        verify(exactly = 0) { registry.ordered() }
        verify(exactly = 0) { sessionContext.set(any(), any(), any(), any(), any()) }
    }

    // S0186: cascade resilience - open() must not abort the strategy chain on uncaught Throwable.
    // Strategy A throws (simulates yt-dlp PyException). Strategy B must still be reached.

    @Test
    fun open_throwing_strategy_does_not_abort_cascade() = runTest {
        val strategyA = mockk<UrlExtractionStrategy>()
        val strategyB = mockk<UrlExtractionStrategy>()
        every { strategyA.id } returns "ytdlp"
        every { strategyB.id } returns "site"
        coEvery { strategyA.probe(any()) } returns ProbeResult.Applicable(
            tentativeMime = null, tentativeSizeBytes = null,
        )
        coEvery { strategyA.open(any(), any()) } throws RuntimeException("simulated PyException")
        coEvery { strategyB.probe(any()) } returns ProbeResult.Applicable(
            tentativeMime = null, tentativeSizeBytes = null,
        )
        coEvery { strategyB.open(any(), any()) } returns OpenResult.NotFound(reason = "not-found-sentinel")
        every { registry.ordered() } returns listOf(strategyA, strategyB)
        every { cookieStore.loadForHostAccountOrBest(any(), any()) } returns emptyList()
        every { cookieStore.loadUserAgentForAccount(any(), any()) } returns null
        every { cookieStore.listAllAccounts() } returns emptyList()

        val result = coordinator.handle("https://example.com/x", noOpCallbacks, null)

        coVerify { strategyA.open(any(), any()) }
        coVerify { strategyB.probe(any()) }
        coVerify { strategyB.open(any(), any()) }
        // Cascade fell through to NotFound - final outcome is NoMediaFound, NOT a thrown exception.
        assert(result is LinkAutoDownloadCoordinator.Result.Failed.NoMediaFound) {
            "Expected NoMediaFound after cascade fall-through, got: $result"
        }
    }

    @Test
    fun cancellation_in_open_propagates_immediately() = runTest {
        val strategyA = mockk<UrlExtractionStrategy>()
        val strategyB = mockk<UrlExtractionStrategy>()
        every { strategyA.id } returns "ytdlp"
        every { strategyB.id } returns "site"
        coEvery { strategyA.probe(any()) } returns ProbeResult.Applicable(
            tentativeMime = null, tentativeSizeBytes = null,
        )
        coEvery { strategyA.open(any(), any()) } throws
            kotlinx.coroutines.CancellationException("user cancelled")
        coEvery { strategyB.probe(any()) } returns ProbeResult.Applicable(
            tentativeMime = null, tentativeSizeBytes = null,
        )
        coEvery { strategyB.open(any(), any()) } returns OpenResult.NotFound(reason = "not-found-sentinel")
        every { registry.ordered() } returns listOf(strategyA, strategyB)
        every { cookieStore.loadForHostAccountOrBest(any(), any()) } returns emptyList()
        every { cookieStore.loadUserAgentForAccount(any(), any()) } returns null
        every { cookieStore.listAllAccounts() } returns emptyList()

        var caughtCancellation = false
        try {
            coordinator.handle("https://example.com/x", noOpCallbacks, null)
        } catch (e: kotlinx.coroutines.CancellationException) {
            caughtCancellation = true
        }

        assert(caughtCancellation) { "CancellationException must propagate, not be swallowed" }
        coVerify(exactly = 0) { strategyB.probe(any()) }
        coVerify(exactly = 0) { strategyB.open(any(), any()) }
    }

    @Test
    fun probe_throwing_already_handled_does_not_regress() = runTest {
        // Regression guard for the existing probe() try/catch (pre-S0186).
        val strategyA = mockk<UrlExtractionStrategy>()
        val strategyB = mockk<UrlExtractionStrategy>()
        every { strategyA.id } returns "ytdlp"
        every { strategyB.id } returns "site"
        coEvery { strategyA.probe(any()) } throws RuntimeException("simulated probe failure")
        coEvery { strategyB.probe(any()) } returns ProbeResult.Applicable(
            tentativeMime = null, tentativeSizeBytes = null,
        )
        coEvery { strategyB.open(any(), any()) } returns OpenResult.NotFound(reason = "not-found-sentinel")
        every { registry.ordered() } returns listOf(strategyA, strategyB)
        every { cookieStore.loadForHostAccountOrBest(any(), any()) } returns emptyList()
        every { cookieStore.loadUserAgentForAccount(any(), any()) } returns null
        every { cookieStore.listAllAccounts() } returns emptyList()

        coordinator.handle("https://example.com/x", noOpCallbacks, null)

        coVerify(exactly = 0) { strategyA.open(any(), any()) }
        coVerify { strategyB.probe(any()) }
    }

    @Test
    fun malformed_or_non_http_url_rejected_before_strategy_work() = runTest {
        val ftpResult = coordinator.handle("ftp://example.com/a.mp4", noOpCallbacks, null)
        val malformedResult = coordinator.handle("http://[invalid", noOpCallbacks, null)

        assert(ftpResult == LinkAutoDownloadCoordinator.Result.Failed.NoMediaFound) {
            "Expected NoMediaFound for ftp scheme, got: $ftpResult"
        }
        assert(malformedResult == LinkAutoDownloadCoordinator.Result.Failed.NoMediaFound) {
            "Expected NoMediaFound for malformed URL, got: $malformedResult"
        }
        verify(exactly = 0) { registry.ordered() }
    }

    @Test
    fun oversized_url_rejected_before_strategy_work() = runTest {
        val oversized = "https://example.com/" + "a".repeat(9000)
        val result = coordinator.handle(oversized, noOpCallbacks, null)

        assert(result == LinkAutoDownloadCoordinator.Result.Failed.NoMediaFound) {
            "Expected NoMediaFound for oversized URL, got: $result"
        }
        verify(exactly = 0) { registry.ordered() }
    }

    @Test
    fun refused_session_with_no_media_prompts_relogin_with_auth_required() = runTest {
        val strategy = mockk<UrlExtractionStrategy>()
        every { strategy.id } returns "ytdlp"
        every { registry.ordered() } returns listOf(strategy)
        every { cookieStore.loadForHostAccountOrBest(any(), any()) } returns emptyList()
        every { cookieStore.listAllAccounts() } returns emptyList()
        every { sessionContext.wasSessionRefused(any()) } returns true
        coEvery { strategy.probe(any()) } returns ProbeResult.Applicable(null, null)
        coEvery { strategy.open(any(), any()) } returns OpenResult.NotFound("ytdlp_not_applicable")

        val url = "https://www.instagram.com/reel/private123/"
        val result = coordinator.handle(url, noOpCallbacks, null)

        assert(result == LinkAutoDownloadCoordinator.Result.Failed.AuthRequired("www.instagram.com", url)) {
            "Expected AuthRequired for refused session without media, got: $result"
        }
    }

    @Test
    fun refused_session_with_successful_anonymous_stream_keeps_saved_result() = runTest {
        val strategy = mockk<UrlExtractionStrategy>()
        val streamBody = mockk<InputStream>(relaxed = true)
        every { strategy.id } returns "ytdlp"
        every { registry.ordered() } returns listOf(strategy)
        every { cookieStore.loadForHostAccountOrBest(any(), any()) } returns emptyList()
        every { cookieStore.listAllAccounts() } returns emptyList()
        every { sessionContext.wasSessionRefused(any()) } returns true
        coEvery { strategy.probe(any()) } returns ProbeResult.Applicable("video/mp4", 1000L)
        coEvery { strategy.open(any(), any()) } returns OpenResult.Stream(
            body = streamBody,
            contentLength = 1000L,
            mime = "video/mp4",
            fileName = "reel.mp4",
            close = {},
        )
        coEvery { writer.writeFromStream(any(), any(), any(), any(), any()) } returns
            LinkDownloadWriter.WriteResult.Saved(
                resourceLabel = "Downloads",
                fileName = "reel.mp4",
                destinationUri = null,
            )

        val result = coordinator.handle("https://www.instagram.com/reel/public123/", noOpCallbacks, null)

        assert(result is LinkAutoDownloadCoordinator.Result.Saved) {
            "Expected Saved when anonymous fallback succeeded despite refused session, got: $result"
        }
    }

    @Test
    fun http_error_from_strategy_maps_to_failed_http_error() = runTest {
        val strategy = mockk<UrlExtractionStrategy>()
        every { strategy.id } returns "direct"
        every { registry.ordered() } returns listOf(strategy)
        every { cookieStore.loadForHostAccountOrBest(any(), any()) } returns emptyList()
        every { cookieStore.listAllAccounts() } returns emptyList()
        coEvery { strategy.probe(any()) } returns ProbeResult.Applicable("text/html", null)
        coEvery { strategy.open(any(), any()) } returns OpenResult.HttpError(404)

        val result = coordinator.handle("https://example.com/missing_404.png", noOpCallbacks, null)

        assert(result == LinkAutoDownloadCoordinator.Result.Failed.HttpError(404)) {
            "Expected Failed.HttpError(404), got: $result"
        }
    }
}
