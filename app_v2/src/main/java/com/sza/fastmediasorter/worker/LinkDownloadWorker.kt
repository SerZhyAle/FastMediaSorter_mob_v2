package com.sza.fastmediasorter.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.NotificationIcons
import com.sza.fastmediasorter.core.notification.NotificationIds
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.domain.model.link.LinkDestinationOverride
import com.sza.fastmediasorter.domain.repository.AuthSessionRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.link.LinkAutoDownloadCoordinator
import com.sza.fastmediasorter.ui.player.dispatch.StandalonePlayerDispatcherActivity
import com.sza.fastmediasorter.ui.share.ReceiveShareActivity
import com.sza.fastmediasorter.ui.share.ShareDownloadResultBus
import com.sza.fastmediasorter.ui.share.messageRes
import com.sza.fastmediasorter.ui.share.qualityFallbackText
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.reflect.KClass

/**
 * S0161: executes a link auto-download in the background so the user can return to the
 * source app (Instagram, browser, etc.) immediately after sharing a URL.
 *
 * Input data:
 *  - [KEY_URL]        - single URL (mutually exclusive with [KEY_URLS]).
 *  - [KEY_URLS]       - string array for batch (multiple URLs from one share intent).
 *  - [KEY_ACCOUNT_ID] - account whose cookies the coordinator should use (single-URL only).
 *
 * The worker posts a [NOTIF_ID_PROGRESS] foreground notification during download, then
 * a separate short-lived result notification when done. For [SocialPreviewOnly] results
 * the result notification includes a "Sign in" action that re-opens [ReceiveShareActivity]
 * with [ReceiveShareActivity.EXTRA_REAUTH_URL] so the full auth flow can restart.
 */
@HiltWorker
class LinkDownloadWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val coordinator: LinkAutoDownloadCoordinator,
    private val authSessionRepository: AuthSessionRepository,
    private val settingsRepository: SettingsRepository,
    private val resultBus: ShareDownloadResultBus,
) : CoroutineWorker(context, workerParams) {

    companion object {
        const val KEY_URL = "link_dl_url"
        const val KEY_ACCOUNT_ID = "link_dl_account_id"
        const val KEY_URLS = "link_dl_urls"

        // S5122: LinkDestinationOverride.encode() of the destination confirmed for this run; absent
        // for a run that uses the configured destination.
        const val KEY_DESTINATION = "link_dl_destination"

        // S5259 / SYSTEM-SHARING 0.2 rule 6: true when enqueued via standing consent so the worker
        // covers downloading only and suppresses foreground auto-open on Activity resume.
        const val KEY_STANDING_CONSENT = "link_dl_standing_consent"

        // S0202: passed through workData so the worker can mirror the activity's auth-retry
        // context. Reserved for future single-URL retry-aware logic; currently unused inside
        // the worker but the share-Activity sets it on every enqueue.
        const val KEY_IS_AUTH_RETRY = "link_dl_is_auth_retry"

        // S0202: encodes the coordinator Result's kind in WorkInfo.outputData so the
        // activity-side observer can trigger NoMediaFound escalation when the worker
        // completes within the watchdog window.
        const val KEY_RESULT_KIND = "link_dl_result_kind"

        const val NOTIFICATION_CHANNEL_ID = "link_download_channel"

        // S5241: progress is quiet; the results channel above keeps announcing the outcome.
        private const val PROGRESS_CHANNEL_ID = "link_download_progress_channel"
        private const val NOTIF_ID_PROGRESS = NotificationIds.LINK_DOWNLOAD_PROGRESS

        // Result notifications are informational; expire them automatically so stale
        // share/download outcomes do not linger in the shade indefinitely.
        private const val RESULT_NOTIFICATION_TIMEOUT_MS = 20 * 60 * 1000L

        private const val PROGRESS_MIN_INTERVAL_MS = 1_000L
        private const val MIN_MULTI_ACCOUNT_COUNT = 2
        private const val REQUEST_CODE_BUCKET_SIZE = 10_000
        private const val REQUEST_CODE_CHOOSE_ACCOUNT_BASE = 30_000
    }

    private var lastProgressKind: KClass<*>? = null
    private var lastProgressKey: String? = null
    private var lastProgressPostAt = 0L

    override suspend fun getForegroundInfo(): ForegroundInfo {
        ensureChannel(context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        return buildForegroundInfo(context.getString(R.string.link_download_notif_text_probing))
    }

    override suspend fun doWork(): Result {
        val url = inputData.getString(KEY_URL)
        val urls = inputData.getStringArray(KEY_URLS)
        val accountId = inputData.getString(KEY_ACCOUNT_ID)
        val isStandingConsent = inputData.getBoolean(KEY_STANDING_CONSENT, false)

        if (url == null && urls.isNullOrEmpty()) {
            Timber.e("LinkDownloadWorker: no url(s) in inputData - aborting")
            return Result.failure()
        }

        // S0202: dual-mode worker - single-URL share runs as a long-running foreground
        // worker (setForeground from getForegroundInfo) so backgrounding the share Activity
        // does not kill the download. Batch mode keeps the existing short-lived expedited
        // path (no setForeground), because batch is enqueued from the share-Activity in a
        // fire-and-forget style and result notifications already cover its UX.
        Timber.i(
            "LinkDownloadWorker: start url=%s batch=%d accountId=%s",
            url ?: "(batch)",
            urls?.size ?: 0,
            accountId,
        )

        val result: LinkAutoDownloadCoordinator.Result = try {
            withContext(destinationContext()) {
                ensureActive()
                if (!urls.isNullOrEmpty()) {
                    coordinator.handleBatch(urls.toList(), silentCallbacks())
                } else {
                    try {
                        val probing = context.getString(R.string.link_download_notif_text_probing)
                        setDataSyncForegroundIfAllowed(buildForegroundInfo(probing))
                    } catch (e: Exception) {
                        e.warnUnlessCancellation("LinkDownloadWorker: setForeground failed (non-fatal)")
                    }
                    ensureActive()
                    coordinator.handle(url!!, progressCallbacks(), accountId)
                }
            }
        } catch (e: CancellationException) {
            // A stop otherwise leaves no line at all, which reads as a hung extractor in a field log.
            Timber.i("LinkDownloadWorker: stopped url=%s reason=%s", url ?: "(batch)", stopReasonLabel())
            throw e
        }

        Timber.i("LinkDownloadWorker: done result=%s", result::class.java.simpleName)
        // Resolve dismiss status and multi-account availability here (suspend context)
        // so postResultNotification stays non-suspend.
        val (isDismissedHost, hasMultipleAccounts) = resolveAccountNotificationState(result, url)
        // S1785: the notification tap is the second "open in player" entry point and must obey the
        // same setting as the foreground auto-open path. Read here (suspend context) so
        // postResultNotification stays non-suspend, and default to false if the read fails - a
        // notification that does not open the player is the recoverable half of the mistake.
        val (openInPlayer, suppressSuccessNotification) = readNotificationSettings()
        val originalUrl = url ?: urls?.firstOrNull() ?: ""
        dispatchResultNotification(
            result = result,
            originalUrl = originalUrl,
            isDismissedHost = isDismissedHost,
            hasMultipleAccounts = hasMultipleAccounts,
            openInPlayer = openInPlayer,
            suppressSuccessNotification = suppressSuccessNotification,
        )
        // S0202: surface the coordinator Result kind in outputData so the share Activity
        // observer can dispatch on it (e.g. unknown-host NoMediaFound auth escalation) when
        // the worker completes before the activity's 4-second watchdog.
        val outputData = androidx.work.Data.Builder()
            .putString(KEY_RESULT_KIND, result::class.java.simpleName)
            .build()
        // S0202: also push the terminal result to the in-memory bus so the foreground
        // Activity (typically MainActivity when the user returns from Instagram/Threads)
        // can present it on resume - toast, open-in-player, or auth-required dialog -
        // without depending on whether the share Activity is still alive.
        // S5259 / SYSTEM-SHARING 0.2 rule 6: standing consent covers downloading only - never
        // opening, executing or importing what was fetched - so skip the bus when enqueued under
        // standing consent; the result notification stays as the explicit user-tapped channel.
        if (!isStandingConsent) {
            runCatching {
                resultBus.publish(
                    ShareDownloadResultBus.Pending(
                        url = url ?: urls?.firstOrNull() ?: "",
                        result = result,
                        notificationShown = true,
                    )
                )
            }.onFailure { Timber.w(it, "result bus emit failed") }
        }
        return Result.success(outputData)
    }

    private fun confirmedDestination(): Long? = inputData.keyValueMap[KEY_DESTINATION] as? Long

    private fun destinationContext(): CoroutineContext =
        confirmedDestination()?.let { LinkDestinationOverride.decode(it) } ?: EmptyCoroutineContext

    private fun stopReasonLabel(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stopReason.toString() else "unknown"

    /** No-op callbacks - progress is not reflected in the notification for simplicity. */
    private fun silentCallbacks() = object : LinkAutoDownloadCoordinator.Callbacks {
        override fun onProgress(state: LinkAutoDownloadCoordinator.ProgressState) = Unit
    }

    /**
     * S0202: progress callbacks for the single-URL foreground mode. Each emission is
     * mirrored into `WorkInfo.progress` (consumed by `ReceiveShareActivity`'s observer
     * via `LinkDownloadProgressCodec.decode`) AND into the ongoing foreground notification
     * (so backgrounded users still see live progress in the system shade).
     *
     * `setProgressAsync` is fire-and-forget - `onProgress` is a non-suspending interface
     * method called from Dispatchers.IO; awaiting the ListenableFuture would force us to
     * either block the IO thread or wrap each callback in a coroutine builder, both of
     * which add latency for no observable benefit.
     */
    private fun progressCallbacks() = object : LinkAutoDownloadCoordinator.Callbacks {
        override fun onProgress(state: LinkAutoDownloadCoordinator.ProgressState) {
            runCatching { setProgressAsync(LinkDownloadProgressCodec.encode(state)) }
            runCatching { updateNotification(state) }
        }
    }

    private fun updateNotification(state: LinkAutoDownloadCoordinator.ProgressState) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val builder = NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(context.getString(R.string.link_download_notif_title_downloading))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(buildCancelAction())
        when (state) {
            LinkAutoDownloadCoordinator.ProgressState.Probing -> {
                builder.setContentText(context.getString(R.string.link_download_notif_text_probing))
                builder.setProgress(0, 0, true)
            }
            LinkAutoDownloadCoordinator.ProgressState.AnalyzingPage -> {
                builder.setContentText(context.getString(R.string.link_download_notif_text_analyzing))
                builder.setProgress(0, 0, true)
            }
            is LinkAutoDownloadCoordinator.ProgressState.Downloading -> {
                val total = state.total
                if (total != null && total > 0L) {
                    val pct = ((state.bytesRead * 100L) / total).toInt().coerceIn(0, 100)
                    builder.setContentText(context.getString(R.string.link_download_notif_text_downloading_pct, pct))
                    builder.setProgress(100, pct, false)
                } else {
                    builder.setContentText(context.getString(R.string.link_download_notif_text_probing))
                    builder.setProgress(0, 0, true)
                }
            }
            is LinkAutoDownloadCoordinator.ProgressState.BatchDownloading -> {
                val pct = if (state.itemCount > 0) {
                    ((state.itemIndex.toLong() * 100L) / state.itemCount).toInt().coerceIn(0, 100)
                } else {
                    0
                }
                builder.setContentText(context.getString(R.string.link_download_notif_text_downloading_pct, pct))
                builder.setProgress(100, pct, false)
            }
        }
        val notification = builder.build()
        val key = notification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString().orEmpty()
        if (!shouldPostProgress(state, key)) return
        nm.notify(NOTIF_ID_PROGRESS, notification)
    }

    // NotificationManager sheds updates above 5/s, so a burst of byte-level callbacks froze the
    // shade and then made it jump. A change of state kind still posts at once.
    @Synchronized
    private fun shouldPostProgress(
        state: LinkAutoDownloadCoordinator.ProgressState,
        key: String,
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        val sameKind = state::class == lastProgressKind
        if (sameKind && (key == lastProgressKey || now - lastProgressPostAt < PROGRESS_MIN_INTERVAL_MS)) {
            return false
        }
        lastProgressKind = state::class
        lastProgressKey = key
        lastProgressPostAt = now
        return true
    }

    // ── Result notification ───────────────────────────────────────────────────

    private suspend fun resolveAccountNotificationState(
        result: LinkAutoDownloadCoordinator.Result,
        singleUrl: String?,
    ): Pair<Boolean, Boolean> {
        val host = when (result) {
            is LinkAutoDownloadCoordinator.Result.Failed.SocialPreviewOnly -> result.host
            is LinkAutoDownloadCoordinator.Result.Failed.AuthRequired -> result.host
            LinkAutoDownloadCoordinator.Result.Failed.NoMediaFound ->
                singleUrl?.let { Uri.parse(it).host.orEmpty() }?.takeIf { it.isNotBlank() }
            else -> null
        }
        return if (host == null) {
            false to false
        } else {
            val isDismissed = runCatching { authSessionRepository.isDismissedForHost(host) }
                .onFailure { it.rethrowIfCancellation() }
                .getOrDefault(false)
            val hasMultiple = !isDismissed && runCatching {
                authSessionRepository.listAccountsForHost(host)
                    .count { !it.isDismissed && it.hasSessionCookie } >= MIN_MULTI_ACCOUNT_COUNT
            }
                .onFailure { it.rethrowIfCancellation() }
                .getOrDefault(false)
            isDismissed to hasMultiple
        }
    }

    private suspend fun readNotificationSettings(): Pair<Boolean, Boolean> {
        val currentSettings = runCatching { settingsRepository.getSettings().first() }
            .onFailure {
                it.warnUnlessCancellation("LinkDownloadWorker: settings read failed - treating defaults as off")
            }
            .getOrNull()
        return (currentSettings?.linkAutoDownloadOpenInPlayer ?: false) to
            (currentSettings?.linkDownloadSuppressSuccessNotification ?: false)
    }

    private fun dispatchResultNotification(
        result: LinkAutoDownloadCoordinator.Result,
        originalUrl: String,
        isDismissedHost: Boolean,
        hasMultipleAccounts: Boolean,
        openInPlayer: Boolean,
        suppressSuccessNotification: Boolean,
    ) {
        if (suppressSuccessNotification && isCompleteSuccess(result)) {
            clearStaleResultSlot(originalUrl, result)
            return
        }
        postResultNotification(
            result,
            originalUrl = originalUrl,
            isDismissedHost = isDismissedHost,
            hasMultipleAccounts = hasMultipleAccounts,
            openInPlayer = openInPlayer,
        )
    }

    private fun clearStaleResultSlot(originalUrl: String, result: LinkAutoDownloadCoordinator.Result) {
        // A retried URL must still clear any stale failure notification in its slot.
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val urlSlot = NotificationIds.slotIn(NotificationIds.LINK_DOWNLOAD_RESULTS, originalUrl.hashCode())
        nm.cancel(urlSlot)
        Timber.i("LinkDownloadWorker: suppressed success notification result=%s", result::class.java.simpleName)
    }

    private fun postResultNotification(
        result: LinkAutoDownloadCoordinator.Result,
        originalUrl: String,
        isDismissedHost: Boolean = false,
        hasMultipleAccounts: Boolean = false,
        openInPlayer: Boolean = false,
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm)

        val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setTimeoutAfter(RESULT_NOTIFICATION_TIMEOUT_MS)

        when (result) {
            is LinkAutoDownloadCoordinator.Result.Saved -> {
                builder
                    .setContentTitle(context.getString(R.string.link_download_notif_title_done))
                    .setContentText(context.getString(R.string.link_download_notif_text_saved, result.fileName))
                // S0257/S1785: tap on the notification body opens StandalonePlayerActivity on the
                // saved file, but only while linkAutoDownloadOpenInPlayer is on. S0257 originally
                // treated the tap as a manual override; that made the setting unable to stop the
                // player from opening at all, which is what the setting exists to do.
                result.openInPlayerUri?.takeIf { openInPlayer }?.let {
                    builder.setContentIntent(buildOpenInPlayerPendingIntent(it, originalUrl))
                }
            }
            is LinkAutoDownloadCoordinator.Result.FellBackToDownloads -> {
                // S0522: when the configured destination was unavailable (or its write failed), tell
                // the user the file went to Downloads instead. A plain "no destination configured"
                // fallback keeps the neutral saved-text - the redirect there needs no explanation.
                val textRes = when (result.reason) {
                    LinkAutoDownloadCoordinator.FallbackReason.ResourceUnavailable,
                    LinkAutoDownloadCoordinator.FallbackReason.ResourceWriteFailed ->
                        R.string.link_download_notif_text_saved_fallback
                    LinkAutoDownloadCoordinator.FallbackReason.NoResourceConfigured ->
                        R.string.link_download_notif_text_saved
                }
                builder
                    .setContentTitle(context.getString(R.string.link_download_notif_title_done))
                    .setContentText(context.getString(textRes, result.fileName))
                // S0257/S1785: see Saved branch.
                result.openInPlayerUri?.takeIf { openInPlayer }?.let {
                    builder.setContentIntent(buildOpenInPlayerPendingIntent(it, originalUrl))
                }
            }
            is LinkAutoDownloadCoordinator.Result.BatchCompleted ->
                applyBatchCompleted(builder, result.summary, originalUrl, openInPlayer)
            LinkAutoDownloadCoordinator.Result.Failed.UnsupportedYouTubeCommunityPost -> {
                builder
                    .setContentTitle(context.getString(R.string.link_download_notif_text_failed))
                    .setContentText(context.getString(R.string.link_autodownload_error_youtube_community_post))
                    .addAction(buildOpenUrlAction(originalUrl))
            }
            is LinkAutoDownloadCoordinator.Result.Failed.SocialPreviewOnly ->
                applySocialPreviewOnly(builder, result, isDismissedHost)
            is LinkAutoDownloadCoordinator.Result.Failed.AuthRequired ->
                applyAuthRequired(builder, result, isDismissedHost, hasMultipleAccounts)
            LinkAutoDownloadCoordinator.Result.Failed.NoMediaFound ->
                applyNoMediaFound(builder, originalUrl, isDismissedHost)
            is LinkAutoDownloadCoordinator.Result.Failed.StreamRefused -> {
                builder
                    .setContentTitle(context.getString(R.string.link_download_notif_text_failed))
                    .setContentText(context.getString(result.reason.messageRes))
            }
            is LinkAutoDownloadCoordinator.Result.Failed -> {
                builder
                    .setContentTitle(context.getString(R.string.link_download_notif_text_failed))
                    .setContentText(failureNotificationBody(result))
            }
        }

        result.qualityFallbackText(context)?.let { note ->
            val text = "${NotificationCompat.getContentText(builder.build())}\n$note"
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(text))
        }

        postInResultSlot(nm, result, originalUrl, builder.build())
    }

    // S5241: only the last finished download stays in the shade. Anything that asks for something keeps
    // one of 100 slots keyed by URL hash, so an unrelated success cannot remove it.
    private fun postInResultSlot(
        nm: NotificationManager,
        result: LinkAutoDownloadCoordinator.Result,
        originalUrl: String,
        notification: Notification,
    ) {
        val urlSlot = NotificationIds.slotIn(NotificationIds.LINK_DOWNLOAD_RESULTS, originalUrl.hashCode())
        if (isCompleteSuccess(result)) {
            // A retried URL must not keep the failure it has just overcome.
            nm.cancel(urlSlot)
            nm.notify(NotificationIds.LINK_DOWNLOAD_DONE, notification)
        } else {
            nm.notify(urlSlot, notification)
        }
    }

    private fun isCompleteSuccess(result: LinkAutoDownloadCoordinator.Result): Boolean = when (result) {
        is LinkAutoDownloadCoordinator.Result.Saved,
        is LinkAutoDownloadCoordinator.Result.FellBackToDownloads,
        -> true
        is LinkAutoDownloadCoordinator.Result.BatchCompleted ->
            result.summary.successCount == result.summary.totalItems
        else -> false
    }

    /**
     * S0211: worker cannot show dialogs. Three branches:
     * - extractor already ran with a valid stored session (hadExistingSession) and host is not
     *   dismissed - offer account picker so the user can retry or add another account (FMSAND-5730).
     * - "don't ask" recorded for this host - quiet failure notification.
     * - no session yet - heads-up sign-in notification with re-auth CTA.
     */
    private fun applyBatchCompleted(
        builder: NotificationCompat.Builder,
        summary: LinkAutoDownloadCoordinator.Result.BatchSummary,
        originalUrl: String,
        openInPlayer: Boolean,
    ) {
        Timber.i(
            "LinkDownloadNotification set total=%d success=%d label=%s",
            summary.totalItems,
            summary.successCount,
            summary.label ?: "<none>",
        )
        val titleRes = if (summary.successCount == 0) {
            R.string.link_download_notif_text_failed
        } else {
            R.string.link_download_notif_title_done
        }
        builder
            .setContentTitle(context.getString(titleRes))
            .setContentText(
                context.getString(
                    R.string.link_download_notif_text_batch_done,
                    summary.successCount,
                    summary.totalItems
                ),
            )
        summary.firstSavedUri?.takeIf { openInPlayer }?.let {
            builder.setContentIntent(buildOpenInPlayerPendingIntent(it, originalUrl))
        }
    }

    private fun failureNotificationBody(result: LinkAutoDownloadCoordinator.Result.Failed): String = when (result) {
        is LinkAutoDownloadCoordinator.Result.Failed.HttpError ->
            context.getString(R.string.link_autodownload_error_http, result.statusCode)
        LinkAutoDownloadCoordinator.Result.Failed.NoNetwork ->
            context.getString(R.string.link_autodownload_error_no_network)
        LinkAutoDownloadCoordinator.Result.Failed.Timeout ->
            context.getString(R.string.link_autodownload_error_timeout)
        LinkAutoDownloadCoordinator.Result.Failed.DownloadCorrupted ->
            context.getString(R.string.link_autodownload_error_corrupted)
        LinkAutoDownloadCoordinator.Result.Failed.MimeBlocked ->
            context.getString(R.string.link_autodownload_error_mime_blocked)
        LinkAutoDownloadCoordinator.Result.Failed.DrmBlocked ->
            context.getString(R.string.s0116_toast_drm_blocked)
        LinkAutoDownloadCoordinator.Result.Failed.StreamingDisabled ->
            context.getString(R.string.s0116_toast_streaming_disabled)
        is LinkAutoDownloadCoordinator.Result.Failed.MuxFailed ->
            context.getString(R.string.s0116_toast_mux_failed, result.codec)
        is LinkAutoDownloadCoordinator.Result.Failed.StreamRefused ->
            context.getString(result.reason.messageRes)
        LinkAutoDownloadCoordinator.Result.Failed.UnsupportedYouTubeCommunityPost ->
            context.getString(R.string.link_autodownload_error_youtube_community_post)
        LinkAutoDownloadCoordinator.Result.Failed.NoMediaFound ->
            context.getString(R.string.link_autodownload_error_no_media)
        is LinkAutoDownloadCoordinator.Result.Failed.SocialPreviewOnly ->
            context.getString(R.string.s0151_toast_content_unavailable)
        is LinkAutoDownloadCoordinator.Result.Failed.AuthRequired ->
            context.getString(R.string.s0116_toast_auth_required, result.host)
        is LinkAutoDownloadCoordinator.Result.Failed.Other ->
            context.getString(R.string.receive_share_cache_failed)
    }

    private fun applySocialPreviewOnly(
        builder: NotificationCompat.Builder,
        result: LinkAutoDownloadCoordinator.Result.Failed.SocialPreviewOnly,
        isDismissedHost: Boolean,
    ) {
        when {
            result.hadExistingSession && !isDismissedHost -> {
                builder
                    .setContentTitle(context.getString(R.string.link_download_notif_text_failed))
                    .setContentText(context.getString(R.string.link_download_notif_text_try_another_account))
                    .addAction(buildChooseAccountAction(result.originalUrl))
            }
            result.hadExistingSession -> {
                builder
                    .setContentTitle(context.getString(R.string.link_download_notif_text_failed))
                    .setContentText(context.getString(R.string.link_download_notif_text_preview_only_signed_in))
            }
            isDismissedHost -> {
                builder
                    .setContentTitle(context.getString(R.string.link_download_notif_text_failed))
                    .setContentText(context.getString(R.string.s0151_toast_content_unavailable))
            }
            else -> {
                builder
                    .setContentTitle(context.getString(R.string.link_download_notif_title_sign_in_needed))
                    .setContentText(context.getString(R.string.link_download_notif_text_sign_in_needed, result.host))
                    .addAction(buildSignInAction(result.originalUrl))
            }
        }
    }

    /**
     * S4549: a login wall (HTTP 401/403 or a login redirect loop) means the stored session, if any, is not
     * accepted by the site. A bare "Download failed" left the user with no file and no way forward, so the
     * notification carries the same sign-in action as the preview-only case; "don't ask" stays respected.
     */
    private fun applyAuthRequired(
        builder: NotificationCompat.Builder,
        result: LinkAutoDownloadCoordinator.Result.Failed.AuthRequired,
        isDismissedHost: Boolean,
        hasMultipleAccounts: Boolean,
    ) {
        if (isDismissedHost) {
            builder
                .setContentTitle(context.getString(R.string.link_download_notif_text_failed))
                .setContentText(context.getString(R.string.s0116_toast_auth_required, result.host))
            return
        }
        builder
            .setContentTitle(context.getString(R.string.link_download_notif_title_sign_in_needed))
            .setContentText(context.getString(R.string.link_download_notif_text_sign_in_needed, result.host))
        if (hasMultipleAccounts) {
            builder.addAction(buildChooseAccountAction(result.originalUrl))
        }
        builder.addAction(buildSignInAction(result.originalUrl))
    }

    private fun applyNoMediaFound(
        builder: NotificationCompat.Builder,
        originalUrl: String,
        isDismissedHost: Boolean,
    ) {
        builder.setContentTitle(context.getString(R.string.link_download_notif_text_failed))
        if (!isDismissedHost && originalUrl.isNotBlank()) {
            builder
                .setContentText(context.getString(R.string.link_download_notif_text_try_another_account))
                .addAction(buildChooseAccountAction(originalUrl))
        } else {
            builder.setContentText(context.getString(R.string.link_autodownload_error_no_media))
        }
    }

    private fun buildChooseAccountAction(url: String): NotificationCompat.Action {
        val intent = Intent(context, ReceiveShareActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ReceiveShareActivity.EXTRA_PICK_ACCOUNT_URL, url)
            confirmedDestination()?.let { putExtra(ReceiveShareActivity.EXTRA_REAUTH_DESTINATION, it) }
        }
        val pi = PendingIntent.getActivity(
            context,
            REQUEST_CODE_CHOOSE_ACCOUNT_BASE + Math.floorMod(url.hashCode(), REQUEST_CODE_BUCKET_SIZE),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Action(
            R.drawable.ic_lock,
            context.getString(R.string.link_download_notif_action_choose_account),
            pi,
        )
    }

    /**
     * Builds a "Sign in" notification action that opens [ReceiveShareActivity] with
     * [ReceiveShareActivity.EXTRA_REAUTH_URL] so the auth flow can restart for [url].
     *
     * PendingIntent targets a non-exported Activity within the same app; the system fires
     * it using the app's own identity so `android:exported="false"` is not a problem.
     */
    private fun buildSignInAction(url: String): NotificationCompat.Action {
        val intent = Intent(context, ReceiveShareActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ReceiveShareActivity.EXTRA_REAUTH_URL, url)
            confirmedDestination()?.let { putExtra(ReceiveShareActivity.EXTRA_REAUTH_DESTINATION, it) }
        }
        val pi = PendingIntent.getActivity(
            context,
            // Request code derived from URL to avoid clobbering PendingIntents for different URLs.
            Math.floorMod(url.hashCode(), 10_000),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Action(
            R.drawable.ic_lock,
            context.getString(R.string.link_download_notif_action_sign_in),
            pi,
        )
    }

    private fun buildOpenUrlAction(url: String): NotificationCompat.Action {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pi = PendingIntent.getActivity(
            context,
            10_000 + Math.floorMod(url.hashCode(), 10_000),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Action(
            R.drawable.ic_open_in_browse,
            context.getString(R.string.action_open),
            pi,
        )
    }

    /**
     * S0257: PendingIntent that opens [StandalonePlayerActivity] on a saved file URI.
     *
     * Used as the content intent of the success result notifications (Saved /
     * FellBackToDownloads / BatchCompleted) so a tap on the notification body launches the
     * player on the freshly downloaded file. Action-button PendingIntents (Sign-in,
     * Open-URL) keep their own ranges; this helper reserves request-code base `20_000` to
     * avoid colliding with `buildSignInAction` (base `0`) and `buildOpenUrlAction` (base
     * `10_000`).
     *
     * `FLAG_ACTIVITY_NEW_TASK` is mandatory because PendingIntents from a worker fire in a
     * non-Activity context. `FLAG_GRANT_READ_URI_PERMISSION` mirrors the in-process player
     * launch in [com.sza.fastmediasorter.ui.share.LinkAutoDownloadResultPresenter.launchPlayer].
     */
    private fun buildOpenInPlayerPendingIntent(uri: Uri, originalUrl: String): PendingIntent {
        // S0393: route through the dispatcher (resolves media family -> specialized host); the legacy
        // StandalonePlayerActivity is @Deprecated. Dispatcher reads intent.data for non-SEND intents.
        val intent = Intent(context, StandalonePlayerDispatcherActivity::class.java)
            .setData(uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return PendingIntent.getActivity(
            context,
            20_000 + Math.floorMod(originalUrl.hashCode(), 10_000),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    // ── Foreground notification (S0202) ───────────────────────────────────────

    /**
     * Builds the ongoing foreground-service notification used by the single-URL
     * share path. The notification is updated incrementally by `updateNotification`
     * (Step 01.5) as the coordinator emits ProgressState events.
     *
     * Posts to the low-importance progress channel (S5241), so a running download never pops up.
     */
    private fun buildForegroundInfo(text: String): ForegroundInfo {
        // S0416: the single-URL doWork path calls setForeground WITHOUT going through
        // getForegroundInfo, so the channel must be ensured here as well. Android 16 rejects a
        // foreground notification posted to a missing channel with
        // CannotPostForegroundServiceNotificationException. ensureChannel is idempotent.
        ensureChannel(context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        val notification = NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(context.getString(R.string.link_download_notif_title_downloading))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .addAction(buildCancelAction())
            .build()
        return DataSyncForeground.workerForegroundInfo(applicationContext, NOTIF_ID_PROGRESS, notification)
    }

    /**
     * Cancel action wired to WorkManager.createCancelPendingIntent - tapping it
     * cancels this worker's unique work, which in turn raises CancellationException
     * inside coordinator.handle (Phase 03 ensures atomic cleanup).
     */
    private fun buildCancelAction(): NotificationCompat.Action {
        val cancelIntent = WorkManager.getInstance(context).createCancelPendingIntent(id)
        return NotificationCompat.Action(
            R.drawable.ic_cancel,
            context.getString(R.string.link_download_notif_action_cancel),
            cancelIntent,
        )
    }

    // ── Channel ───────────────────────────────────────────────────────────────

    private fun ensureChannel(nm: NotificationManager) {
        // Channels are API 26; below it (legacy, API 23) a notification needs none.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (nm.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
            val results = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                context.getString(R.string.link_download_notif_channel_name),
                // HIGH = heads-up notification (pops up visibly without needing to open the shade)
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.link_download_notif_channel_description)
            }
            nm.createNotificationChannel(results)
        }
        if (nm.getNotificationChannel(PROGRESS_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    PROGRESS_CHANNEL_ID,
                    context.getString(R.string.link_download_notif_progress_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }
}
