package com.sza.fastmediasorter.domain.usecase.link

import android.net.Uri
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.link.LinkDownloadWriter
import com.sza.fastmediasorter.data.link.LinkUrlCanonicalizer
import com.sza.fastmediasorter.data.link.auth.KnownAuthResources
import com.sza.fastmediasorter.data.link.cookie.EncryptedCookieStore
import com.sza.fastmediasorter.data.link.cookie.LinkDownloadSessionContext
import com.sza.fastmediasorter.data.link.cookie.registrableDomainOrNull
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.SaveFallbackReason
import com.sza.fastmediasorter.domain.model.link.MediaQualityPreference
import com.sza.fastmediasorter.domain.model.link.QualityFallback
import com.sza.fastmediasorter.domain.model.link.forCurrentRun
import com.sza.fastmediasorter.domain.repository.AuthSessionRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.link.streaming.PipelineOutcome
import com.sza.fastmediasorter.domain.usecase.link.streaming.StreamRefusal
import com.sza.fastmediasorter.domain.usecase.link.streaming.StreamingPipeline
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber
import java.io.FileInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpCookie
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LinkAutoDownloadCoordinator @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val registry: LinkExtractionRegistry,
    private val writer: LinkDownloadWriter,
    private val streamingPipeline: StreamingPipeline,
    private val authSessionRepository: AuthSessionRepository,
    private val sessionContext: LinkDownloadSessionContext,
    private val cookieStore: EncryptedCookieStore,
    private val urlCanonicalizer: LinkUrlCanonicalizer,
    private val contract: YtMusicAudioOnlyContract,
    // S0973: empty in every flavor except noLegal, where it holds the humanized carousel pacer.
    private val pacers: Set<@JvmSuppressWildcards LinkDownloadPacer>,
) {

    // S0176: resolves the stored host whose cookies should be applied to the current run.
    // Order: exact host match first; eTLD+1 registrable-domain fallback second.
    // accountId selection is deterministic so the dynamic WebView flow cannot rely on the
    // shared HTTP cookie bridge to mask misses.
    private fun resolveSessionHost(host: String, accountId: String?): String? {
        // Exact match - fastest path, backward compatible.
        // S1776: one account-or-best read replaces the deprecated best-only branch.
        val exactCookies = cookieStore.loadForHostAccountOrBest(host, accountId)
        if (exactCookies.isNotEmpty()) return host

        // eTLD+1 fallback - scan all accounts for a matching registrable domain.
        val reg = registrableDomainOrNull(host) ?: return null
        val match = if (accountId != null) {
            cookieStore.listAllAccounts()
                .firstOrNull { (h, e) ->
                    e.accountId == accountId && e.cookieCount > 0 && registrableDomainOrNull(h) == reg
                }
        } else {
            cookieStore.listAllAccounts()
                .firstOrNull { (h, e) -> e.cookieCount > 0 && registrableDomainOrNull(h) == reg }
        }
        return match?.first
    }

    // S0176: uses resolveSessionHost() so that www.instagram.com falls back to the
    // instagram.com stored session when the exact host has no cookies. Returns the
    // resolved stored host so handle() can pass it to markLastUsed().
    // S0182: also loads the pinned User-Agent captured at login time and pushes it
    // into LinkDownloadSessionContext so every downstream stack (yt-dlp, OkHttp)
    // sends the same UA Meta/anti-bot first saw with these cookies.
    // S0190: optional audioOnly hint is propagated from canonicalize() - true for
    // YouTube Music share URLs so the downstream extractor picks an audio-only format.
    private fun applySessionContext(host: String, accountId: String?, audioOnly: Boolean, owner: Any): String? {
        val resolvedHost = resolveSessionHost(host, accountId)
        val cookies: List<HttpCookie> = if (resolvedHost != null) {
            cookieStore.loadForHostAccountOrBest(resolvedHost, accountId)
        } else {
            emptyList()
        }
        if (resolvedHost == null || cookies.isEmpty()) {
            // S0260: shared skip-logger for both early-return paths so a single grep
            // discovers every case where the session-context (and audioOnly hint) was
            // not actually applied. The hint propagation chain is critical for YTMusic
            // audio-share - if this fires with audioOnly=true the hint is being dropped.
            Timber.d(
                "session context skipped host=%s reason=%s audioOnly=%b",
                host,
                if (resolvedHost == null) "no_resolved_host" else "no_cookies",
                audioOnly,
            )
            // S0260 (2026-05-21): even when there are no stored cookies / UA to apply,
            // the audioOnly hint must still propagate so YtDlpExtractionStrategy picks an
            // audio-only format. Before this branch existed, every YouTube Music share
            // for a user who never logged in (which after S0281 is the only legal path
            // for google-OAuth-only hosts) silently downloaded an MP4 and was then
            // rejected by YtMusicAudioOnlyContract as a non-audio artifact. We seed the
            // session with empty cookies and a null UA so the hint travels via the
            // existing sessionContext channel without falsely claiming an authenticated
            // session.
            if (audioOnly) {
                val sessionHost = resolvedHost ?: host
                sessionContext.set(sessionHost, emptyList(), null, audioOnly = true, owner = owner)
                Timber.d(
                    "applySessionContext: propagate audioOnly hint without cookies sessionHost=%s",
                    sessionHost,
                )
            }
            return resolvedHost
        }
        // S0182: pull UA for the same (resolvedHost, accountId) the cookies came from.
        // If accountId is null, scan accounts under resolvedHost for any active entry
        // that recorded a UA (best-effort fallback used by the auto path).
        val pinnedUa = if (accountId != null) {
            cookieStore.loadUserAgentForAccount(resolvedHost, accountId)
        } else {
            cookieStore.listAccounts(resolvedHost)
                .asSequence()
                .mapNotNull { e -> cookieStore.loadUserAgentForAccount(resolvedHost, e.accountId) }
                .firstOrNull()
        }
        sessionContext.set(resolvedHost, cookies, pinnedUa, audioOnly, owner)
        Timber.i(
            "applying stored session: host=%s resolvedHost=%s accountId=%s cookies=%d ua=%s",
            host,
            resolvedHost,
            accountId ?: "auto",
            cookies.size,
            pinnedUa?.take(60) ?: "(none)",
        )
        Timber.d(
            "LinkAutoDownloadCoordinator: session context applied host=%s resolvedHost=%s accountId=%s cookies=%d",
            host,
            resolvedHost,
            accountId ?: "auto",
            cookies.size,
        )
        Timber.d(
            "session context state host=%s resolvedHost=%s cookies=%d audioOnly=%b",
            host,
            resolvedHost,
            cookies.size,
            audioOnly,
        )
        return resolvedHost
    }

    suspend fun handle(url: String, callbacks: Callbacks, accountId: String? = null): Result {
        val settings = settingsRepository.getSettings().first().forCurrentRun()
        if (!settings.linkAutoDownloadEnabled) {
            return Result.Failed.Other(IllegalStateException("auto_download_disabled"))
        }

        // S0190: rewrite well-known equivalent URLs (music.youtube.com, m.youtube.com,
        // youtube.com/shorts/<id>) to a canonical form recognised by both yt-dlp and
        // NewPipe upstream. Cookie host resolution below also benefits because the
        // canonical host (youtube.com) is what EncryptedCookieStore is keyed by.
        // The audioOnly hint is set only when the original host was music.youtube.com -
        // propagated into LinkDownloadSessionContext so downstream extractors can pick
        // an audio-only format.
        val canonical = urlCanonicalizer.canonicalize(url)
        Timber.d(
            "canonical orig=%s canonical=%s audioOnly=%b",
            url.take(120),
            canonical.url.take(120),
            canonical.audioOnly,
        )
        // SYSTEM-SHARING 0.2 rule 6: reject unsupported schemes, malformed or oversized URLs early
        // before running any extractor strategy or network probe.
        val parsedUrl = canonical.url.toHttpUrlOrNull()
        if (parsedUrl == null || canonical.url.length > MAX_URL_LENGTH) {
            Timber.i("LinkAutoDownloadCoordinator: rejected malformed or oversized url len=%d", canonical.url.length)
            return Result.Failed.NoMediaFound
        }
        unsupportedContentFailure(canonical.url)?.let { unsupported ->
            Timber.i("rejected unsupported YouTube community post before extraction url=%s", canonical.url.take(120))
            return unsupported
        }

        val host = parsedUrl.host
        // S3843: per-run key so a concurrent download can neither read nor clear this run's session.
        val sessionOwner = Any()
        val appliedSessionHost =
            if (host.isNotBlank()) {
                applySessionContext(host, accountId, canonical.audioOnly, sessionOwner)
            } else {
                null
            }
        val result = try {
            handleUrl(
                url = canonical.url,
                settings = settings,
                callbacks = callbacks,
                accountId = accountId,
                originalUrl = url,
                canonicalAudioOnly = canonical.audioOnly,
            ).let { outcome -> revokedSessionOrNull(outcome, canonical.url, sessionOwner) ?: outcome }
        } finally {
            sessionContext.clear(sessionOwner)
        }

        if (accountId != null && host.isNotBlank() && (result is Result.Saved || result is Result.FellBackToDownloads)) {
            runCatching { authSessionRepository.markLastUsed(appliedSessionHost ?: host, accountId) }
                .onFailure { it.rethrowIfCancellation() }
        }
        return result
    }

    /**
     * S4509: a server that deletes the signed-in session cookie mid-run and then serves only the
     * preview has revoked the login; reporting that as preview-only or no-media hides the re-login
     * the user actually needs. The same holds when an extractor (such as yt-dlp on Instagram 401)
     * recorded the session as refused and the anonymous fallback still found no media.
     */
    private fun revokedSessionOrNull(outcome: Result, url: String, sessionOwner: Any): Result? {
        val host = url.toHttpUrlOrNull()?.host
        val previewLike = outcome is Result.Failed.SocialPreviewOnly || outcome is Result.Failed.NoMediaFound
        val sessionCookies = KnownAuthResources.matchHost(host)?.sessionCookieNames.orEmpty()
        val revoked = if (previewLike && host != null) {
            sessionContext.serverDeletedCookies(sessionOwner).intersect(sessionCookies)
        } else {
            emptySet()
        }
        val sessionRefused = previewLike && host != null && sessionContext.wasSessionRefused(sessionOwner)
        return when {
            host != null && revoked.isNotEmpty() -> {
                Timber.i("LinkAutoDownloadCoordinator: session revoked by server host=%s cookies=%s", host, revoked)
                Result.Failed.AuthRequired(host = host, originalUrl = url)
            }
            host != null && sessionRefused -> {
                Timber.i("LinkAutoDownloadCoordinator: session refused, prompting re-login host=%s", host)
                Result.Failed.AuthRequired(host = host, originalUrl = url)
            }
            else -> null
        }
    }

    suspend fun handleBatch(urls: List<String>, callbacks: Callbacks): Result {
        val settings = settingsRepository.getSettings().first().forCurrentRun()
        if (!settings.linkAutoDownloadEnabled) {
            return Result.Failed.Other(IllegalStateException("auto_download_disabled"))
        }

        // S0190: canonicalize before distinct() so YouTube equivalents (e.g.
        // shorts/<id> vs watch?v=<id>) collapse into a single batch item.
        // Batch path is audio-hint-agnostic: a mixed-host batched share with YTMusic
        // entries is a corner case not covered by Phase D (the audioOnly flag is
        // dropped here on purpose).
        val items = urls
            .map(String::trim)
            .filter { it.isNotBlank() }
            .filter { it.length <= MAX_URL_LENGTH }
            .filter { it.toHttpUrlOrNull() != null }
            .map { urlCanonicalizer.canonicalize(it).url }
            .distinct()
            .map { SiteBatchItem(url = it) }

        if (items.isEmpty()) return Result.Failed.NoMediaFound
        if (items.size == 1) return handleUrl(items.first().url, settings, callbacks)

        return runBatch(
            batch = OpenResult.Batch(items = items),
            settings = settings,
            callbacks = callbacks,
        )
    }

    private suspend fun handleUrl(
        url: String,
        settings: AppSettings,
        callbacks: Callbacks,
        accountId: String? = null,
        originalUrl: String = url,
        canonicalAudioOnly: Boolean = false,
    ): Result {
        unsupportedContentFailure(url)?.let { unsupported ->
            Timber.i("rejected unsupported YouTube community post in batch/direct path url=%s", url.take(120))
            return unsupported
        }
        callbacks.onProgress(ProgressState.Probing)

        var openedStream: OpenResult.Stream? = null
        var socialPreviewHost: String? = null
        // A stored session the site refused is dead: hasAnySession() still counts it, so the preview-only
        // result would otherwise claim a live sign-in and offer no way to sign in again.
        var previewSessionRefused = false
        // S0822: set when a probe fails with an okhttp redirect loop on a known social host -
        // the login wall bounced the request in circles, so this is an auth problem (actionable
        // re-login) rather than a genuine "no media on the page".
        var loginWallSuspected = false
        try {
            for (strategy in registry.ordered()) {
                callbacks.onProgress(ProgressState.Probing)
                val probe = try {
                    strategy.probe(url)
                } catch (throwable: Throwable) {
                    if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                    if (isLoginWallRedirectLoop(throwable) &&
                        KnownAuthResources.matchHost(url.toHttpUrlOrNull()?.host) != null
                    ) {
                        loginWallSuspected = true
                    }
                    Timber.w(throwable, "LinkAutoDownloadCoordinator: probe threw for %s", strategy.id)
                    continue
                }

                when (probe) {
                    is ProbeResult.Applicable -> {
                        callbacks.onProgress(
                            if (strategy.id == DYNAMIC_STRATEGY_ID) {
                                ProgressState.AnalyzingPage
                            } else {
                                ProgressState.Downloading(0L, probe.tentativeSizeBytes)
                            },
                        )
                        val opened = try {
                            strategy.open(url) { read, total ->
                                callbacks.onProgress(ProgressState.Downloading(read, total))
                            }
                        } catch (throwable: Throwable) {
                            // S0186: open() can throw uncaught Throwable (notably PyException
                            // from yt-dlp via Chaquopy). Without this catch the for-loop aborts
                            // and subsequent strategies (NewPipe site, html, dynamic) never get
                            // a chance. CancellationException is re-thrown so user-triggered
                            // cancellation still propagates.
                            if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                            Timber.w(throwable, "LinkAutoDownloadCoordinator: open threw for %s", strategy.id)
                            continue
                        }
                        val urlHost = url.toHttpUrlOrNull()?.host ?: ""
                        if (KnownAuthResources.isPreviewSensitiveHost(urlHost)) {
                            Timber.d(
                                "link-diag: host=%s strategy=%s sessionApplied=%s outcome=%s",
                                urlHost,
                                strategy.id,
                                accountId != null,
                                outcomeKindOf(opened),
                            )
                        }
                        when (opened) {
                            is OpenResult.Stream -> {
                                openedStream = opened
                                break
                            }
                            is OpenResult.Streaming -> {
                                return runStreaming(
                                    opened,
                                    settings,
                                    callbacks,
                                    originalUrl,
                                    canonicalAudioOnly,
                                    accountId,
                                )
                            }
                            is OpenResult.Batch -> return runBatch(opened, settings, callbacks)
                            is OpenResult.SocialPreviewOnly -> {
                                Timber.i(
                                    "preview-only result: host=%s strategy=%s accountId=%s sessionRefused=%s",
                                    opened.host,
                                    strategy.id,
                                    accountId ?: "none",
                                    opened.sessionRefused,
                                )
                                if (socialPreviewHost == null) socialPreviewHost = opened.host
                                if (opened.sessionRefused) previewSessionRefused = true
                                continue
                            }
                            is OpenResult.NotFound -> continue
                            is OpenResult.Blocked -> when (opened.reason) {
                                BlockedReason.MimeNotAllowed,
                                BlockedReason.NonHttpScheme,
                                BlockedReason.RedirectToNonHttp,
                                -> return Result.Failed.MimeBlocked

                                BlockedReason.DrmProtected -> return Result.Failed.DrmBlocked
                                BlockedReason.StreamingDisabled -> return Result.Failed.StreamingDisabled
                                BlockedReason.MuxFailed -> return Result.Failed.MuxFailed(codec = "unknown")
                                BlockedReason.AuthRequired -> {
                                    Timber.i(
                                        "login wall detected: host=%s strategy=%s accountId=%s",
                                        url.toHttpUrlOrNull()?.host ?: url,
                                        strategy.id,
                                        accountId ?: "none",
                                    )
                                    return Result.Failed.AuthRequired(
                                        host = url.toHttpUrlOrNull()?.host ?: url,
                                        originalUrl = url,
                                    )
                                }
                            }
                            is OpenResult.HttpError -> return Result.Failed.HttpError(opened.statusCode)
                            is OpenResult.Error -> return mapIoError(opened.cause)
                        }
                    }
                    ProbeResult.NotApplicable -> Unit
                    is ProbeResult.TransientError -> {
                        if (isLoginWallRedirectLoop(probe.cause) &&
                            KnownAuthResources.matchHost(url.toHttpUrlOrNull()?.host) != null
                        ) {
                            loginWallSuspected = true
                        }
                        Timber.w(probe.cause, "LinkAutoDownloadCoordinator: probe transient for %s", strategy.id)
                    }
                }
            }

            val stream = openedStream
            if (stream == null) {
                val previewHost = socialPreviewHost
                if (previewHost != null) {
                    val hadSession = !previewSessionRefused && runCatching {
                        authSessionRepository.hasAnySession(
                            previewHost
                        )
                    }.onFailure { it.rethrowIfCancellation() }
                        .getOrDefault(false)
                    val accountDisplayName = accountId?.let { id ->
                        runCatching {
                            authSessionRepository.listAccountsForHost(previewHost)
                                .firstOrNull { it.accountId == id }
                                ?.displayName
                        }.onFailure { it.rethrowIfCancellation() }
                            .getOrNull()
                    }
                    return Result.Failed.SocialPreviewOnly(
                        host = previewHost,
                        originalUrl = url,
                        hadExistingSession = hadSession,
                        accountId = accountId,
                        accountDisplayName = accountDisplayName,
                    )
                }
                if (loginWallSuspected) {
                    val wallHost = url.toHttpUrlOrNull()?.host ?: url
                    Timber.i(
                        "LinkAutoDownloadCoordinator: login-wall redirect loop host=%s account=%s",
                        wallHost,
                        accountId ?: "none",
                    )
                    return Result.Failed.AuthRequired(host = wallHost, originalUrl = url)
                }
                Timber.i(
                    "no real media found after analysis: host=%s accountId=%s",
                    url.toHttpUrlOrNull()?.host ?: url,
                    accountId ?: "none",
                )
                return Result.Failed.NoMediaFound
            }
            return writeStreamResult(
                stream = stream,
                settings = settings,
                callbacks = callbacks,
                originalUrl = originalUrl,
                canonicalAudioOnly = canonicalAudioOnly,
            )
        } finally {
            openedStream?.close?.invoke()
        }
    }

    private suspend fun writeStreamResult(
        stream: OpenResult.Stream,
        settings: AppSettings,
        callbacks: Callbacks,
        originalUrl: String,
        canonicalAudioOnly: Boolean,
    ): Result {
        // Validate before persistence because resource-backed saves do not always expose
        // a deletable Uri after the file is written.
        enforceYtMusicAudioOnlyContract(
            originalUrl = originalUrl,
            canonicalAudioOnly = canonicalAudioOnly,
            resultMime = stream.mime,
            resultFileName = stream.fileName,
        )?.let { return it }

        val writeResult = writer.writeFromStream(
            stream = stream.body,
            mime = stream.mime,
            suggestedFileName = stream.fileName,
            resourceId = settings.linkAutoDownloadResourceId,
            onBytesCopied = { bytes ->
                callbacks.onProgress(ProgressState.Downloading(bytes, stream.contentLength))
            },
        )

        // S0257: `openInPlayerUri` is unconditionally populated from `destinationUri` so the
        // download-result notification (LinkDownloadWorker.postResultNotification) can build a
        // tap-to-open PendingIntent. Whether the player auto-opens in the foreground share path
        // is still gated by `settings.linkAutoDownloadOpenInPlayer` - that gate now lives in
        // LinkAutoDownloadResultPresenter, not here.
        return when (writeResult) {
            is LinkDownloadWriter.WriteResult.Saved -> {
                Timber.i(
                    "real media saved: file=%s mime=%s resource=%s",
                    writeResult.fileName,
                    stream.mime,
                    writeResult.resourceLabel,
                )
                Result.Saved(
                    resourceLabel = writeResult.resourceLabel,
                    fileName = writeResult.fileName,
                    mime = stream.mime,
                    openInPlayerUri = writeResult.destinationUri,
                )
            }
            is LinkDownloadWriter.WriteResult.FellBackToDownloads -> {
                Timber.i(
                    "real media saved via fallback: file=%s reason=%s",
                    writeResult.fileName,
                    writeResult.reason,
                )
                Result.FellBackToDownloads(
                    fileName = writeResult.fileName,
                    reason = when (writeResult.reason) {
                        SaveFallbackReason.NoResourceConfigured -> FallbackReason.NoResourceConfigured
                        SaveFallbackReason.ResourceUnavailable -> FallbackReason.ResourceUnavailable
                        SaveFallbackReason.ResourceWriteFailed -> FallbackReason.ResourceWriteFailed
                    },
                    openInPlayerUri = writeResult.destinationUri,
                )
            }
            is LinkDownloadWriter.WriteResult.Failed -> Result.Failed.Other(writeResult.cause)
            is LinkDownloadWriter.WriteResult.Corrupted -> {
                Timber.i(
                    "download rejected as corrupted: kind=%s bytes=%d mime=%s",
                    writeResult.sniffedKind,
                    writeResult.bytesWritten,
                    stream.mime,
                )
                Result.Failed.DownloadCorrupted
            }
        }
    }

    private suspend fun runBatch(
        batch: OpenResult.Batch,
        settings: AppSettings,
        callbacks: Callbacks,
    ): Result {
        if (batch.items.isEmpty()) return Result.Failed.NoMediaFound

        val failures = mutableListOf<Result.BatchFailure>()
        var successCount = 0
        // S0257: capture the URI of the first successfully saved item so the batch result
        // notification can build a tap-to-open PendingIntent on that file.
        var firstSavedUri: Uri? = null
        var qualityFallback: QualityFallback? = null
        batch.items.forEachIndexed { index, item ->
            val itemIndex = index + 1
            callbacks.onProgress(
                ProgressState.BatchDownloading(
                    itemIndex = itemIndex,
                    itemCount = batch.items.size,
                    itemTitle = item.title,
                    bytesRead = 0L,
                    total = null,
                ),
            )

            // S0973: humanized pause BETWEEN items (never before the first). The next-item progress
            // was already emitted above, so the UI shows "item N", not a hang. `delay` is cancellable,
            // so cancelling the download interrupts the pause immediately. Empty set (non-noLegal) = no-op.
            if (index > 0) pacers.firstOrNull()?.pauseBetweenItems()

            val itemCallbacks = object : Callbacks {
                override fun onProgress(state: ProgressState) {
                    when (state) {
                        ProgressState.Probing,
                        ProgressState.AnalyzingPage,
                        -> callbacks.onProgress(
                            ProgressState.BatchDownloading(
                                itemIndex = itemIndex,
                                itemCount = batch.items.size,
                                itemTitle = item.title,
                                bytesRead = 0L,
                                total = null,
                            ),
                        )

                        is ProgressState.Downloading -> callbacks.onProgress(
                            ProgressState.BatchDownloading(
                                itemIndex = itemIndex,
                                itemCount = batch.items.size,
                                itemTitle = item.title,
                                bytesRead = state.bytesRead,
                                total = state.total,
                            ),
                        )

                        is ProgressState.BatchDownloading -> callbacks.onProgress(state)
                    }
                }
            }

            when (val itemResult = handleUrl(item.url, settings, itemCallbacks)) {
                is Result.Saved -> {
                    successCount += 1
                    // S0257: first successful save wins the slot - subsequent saves do not
                    // overwrite it, preserving "first downloaded" semantics for the notification.
                    if (firstSavedUri == null) firstSavedUri = itemResult.openInPlayerUri
                    qualityFallback = qualityFallback ?: itemResult.qualityFallback
                }

                is Result.FellBackToDownloads -> {
                    successCount += 1
                    if (firstSavedUri == null) firstSavedUri = itemResult.openInPlayerUri
                    qualityFallback = qualityFallback ?: itemResult.qualityFallback
                }

                is Result.BatchCompleted -> failures += Result.BatchFailure(
                    title = item.title ?: item.url,
                    failure = Result.Failed.Other(IllegalStateException("nested_batch_not_supported")),
                )

                is Result.Failed -> failures += Result.BatchFailure(
                    title = item.title ?: item.url,
                    failure = itemResult,
                )
            }
        }

        return Result.BatchCompleted(
            summary = Result.BatchSummary(
                label = batch.label,
                totalItems = batch.items.size,
                successCount = successCount,
                failures = failures,
                firstSavedUri = firstSavedUri,
                qualityFallback = qualityFallback,
            ),
        )
    }

    private fun mapIoError(cause: Throwable): Result.Failed {
        return when (cause) {
            is UnknownHostException, is ConnectException -> Result.Failed.NoNetwork
            is SocketTimeoutException -> Result.Failed.Timeout
            is IOException -> Result.Failed.NoNetwork
            else -> Result.Failed.Other(cause)
        }
    }

    private fun unsupportedContentFailure(url: String): Result.Failed? {
        return if (isYouTubeCommunityPostUrl(url)) {
            Result.Failed.UnsupportedYouTubeCommunityPost
        } else {
            null
        }
    }

    private fun isYouTubeCommunityPostUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        val host = parsed.host.lowercase()
        if (host != "youtube.com" && host != "www.youtube.com") return false

        val segments = parsed.pathSegments
        // Match the stable /post/<id> shape instead of the current Ugk* prefix so the
        // guard survives future YouTube ID-format changes without another extractor round-trip.
        return segments.size >= 2 && segments[0] == "post" && segments[1].isNotBlank()
    }

    private suspend fun runStreaming(
        streaming: OpenResult.Streaming,
        settings: AppSettings,
        callbacks: Callbacks,
        originalUrl: String,
        canonicalAudioOnly: Boolean,
        accountId: String?,
    ): Result {
        val quality = MediaQualityPreference.fromSettings(
            maxResolution = settings.linkDownloadMaxResolution,
            audioOnly = settings.linkDownloadAudioOnly,
        )
        val outcome = streamingPipeline.fetchAndRemux(
            manifest = streaming.manifest,
            fileName = streaming.tentativeFileName,
            quality = quality,
            accountId = accountId,
        ) { read, total ->
            callbacks.onProgress(ProgressState.Downloading(read, total))
        }
        return when (outcome) {
            is PipelineOutcome.Success -> {
                val input = FileInputStream(outcome.file)
                try {
                    enforceYtMusicAudioOnlyContract(
                        originalUrl = originalUrl,
                        canonicalAudioOnly = canonicalAudioOnly,
                        resultMime = outcome.mime,
                        resultFileName = streaming.tentativeFileName,
                    )?.let { return it }

                    val writeResult = writer.writeFromStream(
                        stream = input,
                        mime = outcome.mime,
                        suggestedFileName = streaming.tentativeFileName,
                        resourceId = settings.linkAutoDownloadResourceId,
                        onBytesCopied = { bytes ->
                            callbacks.onProgress(ProgressState.Downloading(bytes, outcome.file.length()))
                        },
                    )
                    // S0257: unconditional `openInPlayerUri`, see comment in the non-streaming
                    // branch above. Foreground-auto-open gate moved into LinkAutoDownloadResultPresenter.
                    when (writeResult) {
                        is LinkDownloadWriter.WriteResult.Saved -> Result.Saved(
                            resourceLabel = writeResult.resourceLabel,
                            fileName = writeResult.fileName,
                            mime = outcome.mime,
                            openInPlayerUri = writeResult.destinationUri,
                            qualityFallback = outcome.qualityFallback,
                        )
                        is LinkDownloadWriter.WriteResult.FellBackToDownloads -> Result.FellBackToDownloads(
                            fileName = writeResult.fileName,
                            reason = when (writeResult.reason) {
                                SaveFallbackReason.NoResourceConfigured -> FallbackReason.NoResourceConfigured
                                SaveFallbackReason.ResourceUnavailable -> FallbackReason.ResourceUnavailable
                                SaveFallbackReason.ResourceWriteFailed -> FallbackReason.ResourceWriteFailed
                            },
                            openInPlayerUri = writeResult.destinationUri,
                            qualityFallback = outcome.qualityFallback,
                        )
                        is LinkDownloadWriter.WriteResult.Failed -> Result.Failed.Other(writeResult.cause)
                        is LinkDownloadWriter.WriteResult.Corrupted -> {
                            Timber.i(
                                "download rejected as corrupted: kind=%s bytes=%d mime=%s",
                                writeResult.sniffedKind,
                                writeResult.bytesWritten,
                                outcome.mime,
                            )
                            Result.Failed.DownloadCorrupted
                        }
                    }
                } finally {
                    runCatching { input.close() }
                    runCatching { outcome.file.delete() }
                }
            }
            PipelineOutcome.DrmBlocked -> Result.Failed.DrmBlocked
            PipelineOutcome.Disabled -> Result.Failed.StreamingDisabled
            is PipelineOutcome.MuxFailed -> Result.Failed.MuxFailed(codec = outcome.codec)
            is PipelineOutcome.Refused -> Result.Failed.StreamRefused(outcome.reason)
            is PipelineOutcome.NetworkError -> mapIoError(outcome.cause)
        }
    }

    private fun enforceYtMusicAudioOnlyContract(
        originalUrl: String,
        canonicalAudioOnly: Boolean,
        resultMime: String?,
        resultFileName: String?,
    ): Result? {
        return when (val outcome = contract.validate(originalUrl, canonicalAudioOnly, resultMime, resultFileName)) {
            YtMusicAudioOnlyContract.ValidationOutcome.Accept -> {
                null
            }
            is YtMusicAudioOnlyContract.ValidationOutcome.Reject -> {
                if (outcome.fallbackAllowed) {
                    null
                } else {
                    Result.Failed.Other(IllegalStateException(YtMusicAudioOnlyContract.USER_FACING_ERROR_KEY))
                }
            }
        }
    }

    interface Callbacks {
        fun onProgress(state: ProgressState)
    }

    sealed interface Result {
        data class Saved(
            val resourceLabel: String,
            val fileName: String,
            val mime: String,
            val openInPlayerUri: Uri?,
            val qualityFallback: QualityFallback? = null,
        ) : Result

        data class FellBackToDownloads(
            val fileName: String,
            val reason: FallbackReason,
            val openInPlayerUri: Uri?,
            val qualityFallback: QualityFallback? = null,
        ) : Result

        data class BatchCompleted(
            val summary: BatchSummary,
        ) : Result

        data class BatchSummary(
            val label: String?,
            val totalItems: Int,
            val successCount: Int,
            val failures: List<BatchFailure>,
            // S0257: URI of the first successfully saved file in the batch, in the order
            // items were processed. `null` when nothing was saved. The download-result
            // notification uses this URI as its content intent so the batch notification
            // tap opens StandalonePlayerActivity on the first downloaded file.
            val firstSavedUri: Uri? = null,
            /** Fallback of the first item that had one. */
            val qualityFallback: QualityFallback? = null,
        ) {
            val failureCount: Int
                get() = failures.size
        }

        data class BatchFailure(
            val title: String,
            val failure: Failed,
        )

        sealed interface Failed : Result {
            data object NoNetwork : Failed
            data object Timeout : Failed
            data object NoMediaFound : Failed
            data object UnsupportedYouTubeCommunityPost : Failed

            /** S0170 BUG-2: media URL was found but the downloaded bytes are not a usable file. */
            data object DownloadCorrupted : Failed
            data object MimeBlocked : Failed
            data class HttpError(val statusCode: Int) : Failed
            data object DrmBlocked : Failed
            data object StreamingDisabled : Failed
            data class MuxFailed(val codec: String) : Failed
            data class StreamRefused(val reason: StreamRefusal) : Failed
            data class AuthRequired(val host: String, val originalUrl: String) : Failed
            data class SocialPreviewOnly(
                val host: String,
                val originalUrl: String,
                val hadExistingSession: Boolean,
                val accountId: String? = null,
                val accountDisplayName: String? = null,
            ) : Failed
            data class Other(val cause: Throwable) : Failed
        }
    }

    enum class FallbackReason {
        NoResourceConfigured,
        ResourceUnavailable,
        ResourceWriteFailed,
    }

    sealed interface ProgressState {
        data object Probing : ProgressState
        data object AnalyzingPage : ProgressState
        data class Downloading(val bytesRead: Long, val total: Long?) : ProgressState
        data class BatchDownloading(
            val itemIndex: Int,
            val itemCount: Int,
            val itemTitle: String?,
            val bytesRead: Long,
            val total: Long?,
        ) : ProgressState
    }

    private companion object {
        const val DYNAMIC_STRATEGY_ID = "dynamic"

        // S0822: okhttp's RetryAndFollowUpInterceptor throws this exact message once a request
        // exceeds its redirect cap. On a curated social host with applied cookies that loop is
        // the login/checkpoint wall bouncing the request in circles, not a transient blip - the
        // request never reaches real media, so it must surface as an auth problem, not "no media".
        private const val REDIRECT_LOOP_MARKER = "Too many follow-up requests"
        private const val MAX_CAUSE_DEPTH = 8
        private const val MAX_URL_LENGTH = 8192

        fun isLoginWallRedirectLoop(throwable: Throwable?): Boolean {
            var cause = throwable
            var depth = 0
            while (cause != null && depth < MAX_CAUSE_DEPTH) {
                if (cause.message?.contains(REDIRECT_LOOP_MARKER, ignoreCase = true) == true) return true
                cause = cause.cause
                depth++
            }
            return false
        }

        fun outcomeKindOf(opened: OpenResult): String = when (opened) {
            is OpenResult.Stream -> "stream"
            is OpenResult.Batch -> "batch(${opened.items.size})"
            is OpenResult.SocialPreviewOnly -> "social-preview-only"
            is OpenResult.NotFound -> "not-found"
            is OpenResult.Blocked -> when (opened.reason) {
                BlockedReason.NonHttpScheme, BlockedReason.RedirectToNonHttp -> "non-http"
                else -> "blocked(${opened.reason})"
            }
            is OpenResult.Streaming -> "streaming"
            is OpenResult.HttpError -> "http-error(${opened.statusCode})"
            is OpenResult.Error -> "error"
        }
    }
}
