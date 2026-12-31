package com.sza.fastmediasorter.ui.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ContextThemeWrapper
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.browser.CctAvailabilityChecker
import com.sza.fastmediasorter.data.browser.CctUnavailableException
import com.sza.fastmediasorter.data.browser.GoogleDomainBrowserLauncher
import com.sza.fastmediasorter.data.browser.GoogleDomainMatcher
import com.sza.fastmediasorter.data.link.auth.KnownAuthResource
import com.sza.fastmediasorter.data.link.auth.KnownAuthResources
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferCoordinator
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferRequest
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferSource
import com.sza.fastmediasorter.ui.exchange.ExchangeSignInActivity
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.ui.share.auth.WebViewAuthDialogFragment
import com.sza.fastmediasorter.ui.share.helpers.AccountSelectionManager
import com.sza.fastmediasorter.ui.share.helpers.LinkDownloadConsentManager
import com.sza.fastmediasorter.ui.share.helpers.ReceiveShareUiFactory
import com.sza.fastmediasorter.ui.share.helpers.SharedPayloadIntakeManager
import com.sza.fastmediasorter.ui.share.helpers.SharedPayloadScreen
import com.sza.fastmediasorter.ui.share.helpers.SharedPayloadText
import com.sza.fastmediasorter.ui.share.helpers.SilentLinkDownloadStarter
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.worker.LinkDownloadProgressCodec
import com.sza.fastmediasorter.worker.LinkDownloadWorker
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject

/**
 * Transparent Activity that intercepts ACTION_SEND / ACTION_SEND_MULTIPLE intents
 * from the system Share sheet and presents FileOperationDestinationDialog so the user
 * can pick a registered destination (or any folder) to save the content.
 *
 * Enabled/disabled at runtime via DefaultPlayerManager.applyShareReceiverState().
 */
@AndroidEntryPoint
class ReceiveShareActivity : AppCompatActivity() {

    // S1329: the auth-offer decisions this screen makes now live on the ViewModel, and the two
    // collaborators it only ever forwarded come from the factory - no domain type is named here (Rule 3).
    private val viewModel: ReceiveShareViewModel by viewModels()

    @Inject lateinit var receiveShareUiFactory: ReceiveShareUiFactory

    @Inject lateinit var resultPresenter: LinkAutoDownloadResultPresenter

    @Inject lateinit var googleDomainBrowserLauncher: GoogleDomainBrowserLauncher

    @Inject lateinit var cctChecker: CctAvailabilityChecker

    @Inject lateinit var browseTransferCoordinator: BrowseFileTransferCoordinator

    // S0901 pattern: application-lifetime scope so temp-file cleanup survives this Activity.
    @Inject
    @ApplicationScope
    lateinit var applicationScope: kotlinx.coroutines.CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private lateinit var accountSelectionManager: AccountSelectionManager

    companion object {
        /**
         * S0161: when set on an incoming Intent, the Activity skips the normal share-intent
         * flow and immediately runs [maybeOfferAuthThenDownload] for the given URL.
         * Used by [LinkDownloadWorker] to re-open this Activity from a "Sign in" notification
         * action after a background download returned [SocialPreviewOnly].
         */
        const val EXTRA_REAUTH_URL = "extra_reauth_url"

        /** S5122: the confirmed destination travelling with [EXTRA_REAUTH_URL], encoded as one long. */
        const val EXTRA_REAUTH_DESTINATION = "extra_reauth_destination"

        /**
         * When set on an incoming Intent from a worker failure notification, opens the saved-account
         * picker for the URL's host so the user can retry with another account.
         */
        const val EXTRA_PICK_ACCOUNT_URL = "extra_pick_account_url"

        /**
         * S0202: dedup key for [WorkManager.enqueueUniqueWork]. The KEEP policy ignores a
         * second share of the same URL ONLY while the prior work is still RUNNING/ENQUEUED;
         * once it finishes (any terminal state), a re-share starts a fresh worker.
         *
         * The key is derived from canonicalized host+path so tracking parameters
         * (utm_*, fbclid, etc.) do not split a single user share into multiple workers.
         */
        private fun uniqueWorkNameFor(url: String): String {
            val u = android.net.Uri.parse(url)
            val key = "${u.host.orEmpty()}${u.path.orEmpty()}"
            return "share_dl_" + Math.abs(key.hashCode()).toString(16)
        }
    }

    // S5123: one directory per share, so a second share cannot overwrite the sources that an earlier
    // background copy is still reading.
    private val tempDir: File by lazy {
        cacheDir.resolve("temp_share/${UUID.randomUUID()}").also { it.mkdirs() }
    }

    private val intake by lazy {
        SharedPayloadIntakeManager(
            activity = this,
            dialogContext = dialogContext,
            ioDispatcher = ioDispatcher,
            stagingDirectory = { tempDir },
            screen = SharedPayloadScreen({ cachedFiles = it }, ::proceedWith, ::cleanupAndFinish),
        )
    }
    private var cachedFiles: List<File> = emptyList()
    private var isFinishTriggered = false
    private var folderPickerActive = false

    // S1370: set once the staged files have been handed to the background transfer work, which then
    // owns their deletion. Leaving it false keeps the pre-existing cleanup for every path that never
    // enqueued - a cancelled pick, a failed permission grab, a share with no destination chosen.
    private var stagedSourcesHandedOff = false

    // S1370: an order is being placed. The destination dialog dismisses itself as soon as it hands the
    // destination back, and its dismiss listener would otherwise finish the screen - and delete the
    // staged sources - before the work is enqueued.
    private var backgroundOrderInFlight = false

    // This Activity runs under the translucent Theme.FastMediaSorter.Transparent. Route every spawned
    // dialog through an explicit Material-themed context instead of the raw host theme chain so the
    // dialog UI keeps the normal app palette and avoids transparent-host theming edge cases.
    private val dialogContext: Context by lazy { ContextThemeWrapper(this, R.style.Theme_FastMediaSorter) }

    // S5122: the destination confirmed for this share, so an auth retry saves where the person chose.
    private var confirmedDestination: Long? = null

    // S0170 BUG-1: the unknown-host auth offer must fire at most once per Activity instance.
    // Without this guard a host whose extraction keeps returning NoMediaFound (e.g. Facebook)
    // loops: offer → login → NoMediaFound → offer → … until the user escapes via Back.
    private var authOfferShown = false

    private var linksSkippedByDisabledDownload = false

    // The picker outlives this process: a recreated instance receives its result at STARTED, while
    // processIntent is still re-caching the shared streams, so the result waits for cachedFiles here.
    private class DeferredFolderPick(val treeUri: Uri?)

    private var deferredFolderPick: DeferredFolderPick? = null

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        folderPickerActive = false
        onFolderPicked(uri)
    }

    private fun onFolderPicked(treeUri: Uri?) {
        if (cachedFiles.isEmpty()) {
            deferredFolderPick = DeferredFolderPick(treeUri)
            return
        }
        if (treeUri != null) {
            copyToSafFolder(treeUri)
        } else {
            // Picker cancelled - re-show destination dialog so user can choose a registered destination
            showDestinationDialog()
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        accountSelectionManager = receiveShareUiFactory.createAccountSelectionManager()

        // S0161: re-auth flow initiated from the worker's "Sign in" notification action.
        // The user tapped "Sign in" after a download failed with SocialPreviewOnly.
        // Must be checked BEFORE the action guard below, which would reject this Intent.
        // S5122: the share aliases are exported, so an outside sender must not reach this path - it
        // starts a request without asking.
        val inAppIntent = LinkDownloadConsentManager.isInAppIntent(this)
        val reAuthUrl = intent?.getStringExtra(EXTRA_REAUTH_URL)?.takeIf { inAppIntent }
        val pickAccountUrl = intent?.getStringExtra(EXTRA_PICK_ACCOUNT_URL)?.takeIf { inAppIntent }
        if (reAuthUrl != null || pickAccountUrl != null) {
            confirmedDestination = LinkDownloadConsentManager.destinationFrom(intent, EXTRA_REAUTH_DESTINATION)
            if (reAuthUrl != null) {
                handleReAuthFromNotification(reAuthUrl)
            } else if (pickAccountUrl != null) {
                maybeOfferAuthThenDownload(pickAccountUrl, isAuthRetry = true, forcePicker = true)
            }
            return
        }

        val action = intent?.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) {
            Timber.w("ReceiveShareActivity: unexpected action=$action, finishing")
            finish()
            return
        }

        processIntent(intent)
    }

    // ── Intent processing ────────────────────────────────────────────────────

    private fun processIntent(intent: Intent) {
        val loadingDialog = showLoadingDialog()
        lifecycleScope.launch {
            try {
                // S0003: when no stream is attached, inspect EXTRA_TEXT for an http(s) URL
                // and route through the auto-download channel if the user opted in.
                val streams = withContext(ioDispatcher) { intake.streams(intent) }
                val text = SharedPayloadText.read(intent)
                if (streams.isEmpty()) {
                    // S5093: this is the app's one text row while the receiver is on, so a server string
                    // arrives here too. It is never logged - an invitation string is a secret.
                    if (viewModel.opensExchangeSignIn(text)) {
                        loadingDialog.dismiss()
                        startActivity(ExchangeSignInActivity.createIntent(this@ReceiveShareActivity, text))
                        cleanupAndFinish()
                        return@launch
                    }
                    val urls = UrlInTextDetector.httpUrls(text)
                    if (urls.isNotEmpty()) {
                        if (viewModel.isLinkAutoDownloadEnabled()) {
                            loadingDialog.dismiss()
                            startAfterConsent(intent, urls, text.orEmpty())
                            return@launch
                        }
                        Timber.i(
                            "ReceiveShareActivity: %d url(s) skipped (linkAutoDownloadEnabled=false); staging text",
                            urls.size,
                        )
                        linksSkippedByDisabledDownload = true
                    }
                }
                val staged = withContext(ioDispatcher) { intake.stage(intent, streams, text) }
                loadingDialog.dismiss()
                intake.offer(intent, staged, message = text.takeIf { streams.isNotEmpty() })
            } catch (e: Exception) {
                loadingDialog.dismiss()
                Timber.e(e, "ReceiveShareActivity: failed to process share intent")
                Toast.makeText(
                    this@ReceiveShareActivity,
                    getString(R.string.receive_share_cache_failed),
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    // S5122: a link the person typed in this app is already their own request; one received from
    // another app reaches the network only after the consent dialog is confirmed.
    private suspend fun startAfterConsent(intent: Intent, urls: List<String>, text: String) {
        val start = {
            if (urls.size == 1) routeSingleLinkAutoDownload(urls.first()) else processLinkAutoDownloadBatch(urls)
        }
        if (LinkDownloadConsentManager.isInAppIntent(this)) {
            start()
            return
        }
        val message = intake.linkMessage(intent, text, urls)
        // S5241: standing consent skips the question. A link that came with other text still asks,
        // or that text would be lost without a word.
        if (message == null && viewModel.isLinkDownloadWithoutAskingEnabled()) {
            SilentLinkDownloadStarter(applicationContext, viewModel::accountIdForDownload)
                .start(urls, uniqueWorkNameFor(urls.first()))
            cleanupAndFinish()
            return
        }
        LinkDownloadConsentManager(
            activity = this,
            dialogContext = dialogContext,
            urls = urls,
            options = viewModel.linkDestinationOptions(),
            // S5123: the download leaves the surrounding text behind, so the dialog shows it and can keep it.
            message = message,
            onConfirmed = { destination ->
                confirmedDestination = destination
                start()
            },
            onDeclined = { cleanupAndFinish() },
        ).show()
    }

    private fun proceedWith(files: List<File>) {
        if (files.isEmpty()) {
            cleanupAndFinish()
            return
        }
        cachedFiles = files
        val earlyPick = deferredFolderPick
        deferredFolderPick = null
        if (earlyPick == null) showDestinationDialog() else onFolderPicked(earlyPick.treeUri)
    }

    /**
     * S0144/S0155/S0157: for any http(s) URL, determine which account to use
     * (0 and not dismissed → offer auth; 0 but dismissed → proceed without auth;
     * 1 → use silently; ≥2 → show picker) then start the download.
     */
    private fun maybeOfferAuthThenDownload(
        url: String,
        isAuthRetry: Boolean = false,
        forcePicker: Boolean = false,
    ) {
        val host = Uri.parse(url).host.orEmpty()
        if (host.isBlank()) {
            processLinkAutoDownload(url, accountId = null)
            return
        }
        // S0281: Google OAuth-only hosts (google.com, accounts.google.com, youtube.com,
        // music.youtube.com and subdomains) cannot store cookies in the local auth store
        // because S0200 ADR-4 mandates Chrome Custom Tabs (no cookie-return channel) and
        // Google's OAuth policy forbids WebView. The auth-offer dialog is architecturally
        // useless for these hosts - route them through the silent unknown-host path.
        if (GoogleDomainMatcher.isGoogleAuthHost(Uri.parse(url))) {
            if (isAuthRetry) processLinkAutoDownload(url, accountId = null) else enqueueLinkDownloadSilent(url)
            return
        }
        val resource = KnownAuthResources.matchHost(host)
        lifecycleScope.launch {
            if (viewModel.isHostDismissed(host)) {
                Timber.i("rejection record found for host, skipping auth dialog: host=%s", host)
                processLinkAutoDownload(url, accountId = null)
                return@launch
            }
            accountSelectionManager.selectAccount(
                host = host,
                activity = this@ReceiveShareActivity,
                onSelected = { account ->
                    processLinkAutoDownload(url, accountId = account.accountId, isAuthRetry = isAuthRetry)
                },
                onNoneAvailable = {
                    Timber.i("no stored auth for host: host=%s", host)
                    offerAuthThenDownload(url, host, resource, dialogType = if (isAuthRetry) "reauth" else "initial")
                },
                onCancelled = {
                    cleanupAndFinish()
                },
                onAddAccount = {
                    Timber.i("add account requested from picker: host=%s", host)
                    startAccountLogin(url, resource?.loginUrl ?: url)
                },
                forcePicker = forcePicker,
            )
        }
    }

    /**
     * S4581: shared by the auth offer and the account picker's add row. The fragment result carries the
     * accountId just created, so the retry downloads with it even when the host went from N to N+1 accounts.
     */
    private fun startAccountLogin(url: String, loginUrl: String) {
        supportFragmentManager.setFragmentResultListener(
            WebViewAuthDialogFragment.RESULT_KEY,
            this@ReceiveShareActivity,
        ) { _, bundle ->
            supportFragmentManager.clearFragmentResultListener(WebViewAuthDialogFragment.RESULT_KEY)
            // S0155: use the accountId the fragment just created - avoids passing
            // null when accounts went from 0→1 (root cause of the bug in on-device test).
            val savedAccountId = bundle.getString(WebViewAuthDialogFragment.RESULT_ACCOUNT_ID)
            // S0170 BUG-1: mark as auth-retry so the escalation block (and the presenter's
            // re-auth dialog) do not fire again on the post-login NoMediaFound / SocialPreviewOnly.
            processLinkAutoDownload(url, accountId = savedAccountId, isAuthRetry = true)
        }
        openAuthFlow(loginUrl, "s0157_webview_auth_offer")
    }

    /**
     * S0166 routes known social hosts through the explicit auth/account decision tree.
     * Unknown hosts keep the standard pipeline and only escalate later if extraction proves it is needed.
     */
    private fun routeSingleLinkAutoDownload(url: String) {
        val host = Uri.parse(url).host.orEmpty()
        val resource = KnownAuthResources.matchHost(host)
        if (resource != null) {
            Timber.i("known social: host=%s", host)
            maybeOfferAuthThenDownload(url)
        } else {
            if (host.isNotBlank()) {
                Timber.i("unknown host, standard pipeline: host=%s", host)
            }
            enqueueLinkDownloadSilent(url)
        }
    }

    /**
     * S0144/S0157: 3-button auth offer when no accounts are saved for [host].
     * Add → WebView login; Skip (neutral) → proceed without auth, no dismissal;
     * Don't ask (negative) → mark dismissed, proceed without auth.
     * [resource] is non-null for known platforms, null for unknown hosts.
     */
    private fun offerAuthThenDownload(
        url: String,
        host: String,
        resource: KnownAuthResource?,
        dialogType: String = "initial",
    ) {
        val displayLabel = resource?.displayName ?: host
        val loginUrl = resource?.loginUrl ?: url
        // S0170 BUG-1: once shown, never re-escalate for this Activity instance regardless of outcome.
        authOfferShown = true
        // S0211: resolve the existing account for [host] async, then build the dialog
        // with a named-account title when found. Falls back to the generic offer wording
        // when no record exists for the host.
        lifecycleScope.launch {
            val existing = runCatching { viewModel.namedAccountForOffer(host) }
                .onFailure { it.rethrowIfCancellation() }
                .getOrNull()
            val resolvedName = existing?.displayName?.trim()?.takeIf { it.isNotBlank() }
            Timber.d(
                "ReceiveShareActivity.offerAuthThenDownload resolvedName=%s host=%s",
                resolvedName ?: "<none>",
                host,
            )
            Timber.i(
                "auth dialog shown: type=%s account=%s host=%s",
                dialogType,
                resolvedName ?: "none",
                host,
            )
            val title: String
            val message: String
            val positiveLabelRes: Int
            if (resolvedName != null) {
                title = getString(R.string.s0155_reauth_title, resolvedName)
                message = getString(R.string.s0155_reauth_message, resolvedName)
                positiveLabelRes = R.string.s0155_reauth_positive
            } else {
                title = getString(R.string.auth_offer_dialog_title, displayLabel)
                message = getString(R.string.auth_offer_dialog_message, displayLabel)
                positiveLabelRes = R.string.auth_offer_dialog_add
            }
            MaterialAlertDialogBuilder(dialogContext)
                .setTitle(title)
                .setMessage(message)
                .setCancelable(false)
                .setPositiveButton(positiveLabelRes) { _, _ ->
                    Timber.i("auth accepted: type=%s host=%s", dialogType, host)
                    startAccountLogin(url, loginUrl)
                }
                .setNeutralButton(R.string.auth_offer_dialog_skip) { _, _ ->
                    Timber.i("auth dismissed (no record created): type=%s host=%s", dialogType, host)
                    // Skip for now - no dismissal recorded; offer will appear again next time the link is shared.
                    // S0170 BUG-1: isAuthRetry=true - do not re-escalate within this share session.
                    processLinkAutoDownload(url, accountId = null, isAuthRetry = true)
                }
                .setNegativeButton(R.string.s0157_auth_offer_dismiss_always) { _, _ ->
                    Timber.i("auth dismissed with rejection record created: type=%s host=%s", dialogType, host)
                    // S0170 BUG-1: await markDismissed before re-running the pipeline - otherwise the
                    // escalation block can read a stale isDismissedForHost() and loop once.
                    lifecycleScope.launch {
                        viewModel.dismissHost(host)
                        processLinkAutoDownload(url, accountId = null, isAuthRetry = true)
                    }
                }
                .showBoundToHost(this@ReceiveShareActivity)
        }
    }

    /**
     * S0161: silently pick the best saved account for [url]'s host (last-used first;
     * null if none) then run a blocking download with progress dialog. No auth picker
     * is shown upfront - auth is offered ONLY if the download returns SocialPreviewOnly.
     */
    private fun enqueueLinkDownloadSilent(url: String) {
        val host = Uri.parse(url).host.orEmpty()
        lifecycleScope.launch {
            val accountId = if (host.isNotBlank()) {
                runCatching { viewModel.accountIdForDownload(host) }
                    .onFailure { it.rethrowIfCancellation() }
                    .getOrNull()
            } else {
                null
            }
            processLinkAutoDownload(url, accountId)
        }
    }

    /**
     * S0161: entry point when the user taps "Sign in" on a worker result notification.
     *
     * If the host is already dismissed (“don’t ask” was previously chosen), skip the
     * auth dialog and re-enqueue the download as-is. Otherwise show the 3-button auth
     * offer immediately - bypassing the account-picker / silent-account path so the
     * user always gets the chance to add or refresh credentials.
     */
    private fun handleReAuthFromNotification(url: String) {
        val host = Uri.parse(url).host.orEmpty()
        // S0281: same rationale as the share path - google-OAuth-only hosts cannot
        // store cookies (CCT has no return channel, Google forbids WebView), so the
        // "Sign in" notification action must not open the auth-offer dialog either.
        // Re-enqueue silently and let the worker run its standard pipeline.
        if (GoogleDomainMatcher.isGoogleAuthHost(Uri.parse(url))) {
            processLinkAutoDownload(url, accountId = null)
            return
        }
        lifecycleScope.launch {
            val dismissed = host.isNotBlank() && viewModel.isHostDismissed(host)
            if (dismissed) {
                // User previously said “don’t ask” - respect that, just re-enqueue.
                processLinkAutoDownload(url, accountId = null)
            } else {
                val resource = if (host.isNotBlank()) KnownAuthResources.matchHost(host) else null
                offerAuthThenDownload(url, host, resource, dialogType = "reauth")
            }
        }
    }

    /**
     * S0202: backgrounding-survival entry point. Shows [LinkAutoDownloadProgressDialog]
     * while a [LinkDownloadWorker] performs the download, then dismisses the activity
     * either when the worker finishes (within the 4-second watchdog) or when the watchdog
     * fires (whichever comes first). After watchdog the foreground notification owns the
     * UX; the activity is gone and the user can return to the source app.
     *
     * BACK or an outside tap only closes the window and leaves the worker running.
     * The dialog's Cancel button routes through `WorkManager.cancelUniqueWork` so the worker
     * tears down its foreground notification and aborts at the next cancellation
     * checkpoint inside the coordinator (Phase 03 of S0202).
     *
     * S0166 §2 Step 0 unknown-host NoMediaFound escalation is preserved best-effort via
     * [handleNoMediaFoundEscalation] when the worker reports SUCCEEDED with the matching
     * result_kind before the watchdog fires.
     *
     * S0155: [accountId] identifies the account whose cookies the worker should use;
     * null means no specific account (coordinator falls back to the store default).
     */
    private fun processLinkAutoDownload(url: String, accountId: String?, isAuthRetry: Boolean = false) {
        Timber.i("ReceiveShareActivity: enqueue worker url=%s accountId=%s retry=%s", url, accountId, isAuthRetry)

        val progressDialog = LinkAutoDownloadProgressDialog(
            activity = this@ReceiveShareActivity,
            onLeave = {
                Timber.i("ReceiveShareActivity: progress window left to background url=%s", url)
                cleanupAndFinish()
            },
            onCancel = {
                // Cancel - propagate to WorkManager so the worker tears down its foreground notification
                // and aborts in-flight extraction at the next ensureActive() checkpoint (Phase 03).
                Timber.i("ReceiveShareActivity: download cancelled by user url=%s", url)
                WorkManager.getInstance(this@ReceiveShareActivity)
                    .cancelUniqueWork(uniqueWorkNameFor(url))
                cleanupAndFinish()
            },
        )
        progressDialog.show()

        val request = OneTimeWorkRequestBuilder<LinkDownloadWorker>()
            .setInputData(
                workDataOf(
                    LinkDownloadWorker.KEY_URL to url,
                    LinkDownloadWorker.KEY_ACCOUNT_ID to accountId,
                    LinkDownloadWorker.KEY_IS_AUTH_RETRY to isAuthRetry,
                    LinkDownloadWorker.KEY_DESTINATION to confirmedDestination,
                ),
            )
            .build()
        val workName = uniqueWorkNameFor(url)
        WorkManager.getInstance(this)
            .enqueueUniqueWork(workName, ExistingWorkPolicy.KEEP, request)

        val workId = request.id
        WorkManager.getInstance(this)
            .getWorkInfoByIdLiveData(workId)
            .observe(this) { info ->
                if (info == null) return@observe
                when (info.state) {
                    WorkInfo.State.RUNNING -> {
                        val state = LinkDownloadProgressCodec.decode(info.progress)
                        if (state != null) progressDialog.update(state)
                    }
                    WorkInfo.State.SUCCEEDED -> {
                        progressDialog.dismiss()
                        val resultKind = info.outputData.getString(LinkDownloadWorker.KEY_RESULT_KIND)
                        if (resultKind == "NoMediaFound") {
                            handleNoMediaFoundEscalation(url, accountId, isAuthRetry)
                        } else {
                            cleanupAndFinish()
                        }
                    }
                    WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                        progressDialog.dismiss()
                        cleanupAndFinish()
                    }
                    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> Unit
                }
            }

        // Watchdog: if the worker has not finished within 4 seconds, dismiss the dialog
        // and let the foreground notification take over the UX. Activity is dismissed so
        // the user can return to the source app immediately.
        lifecycleScope.launch {
            delay(4_000)
            if (!isFinishTriggered) {
                progressDialog.dismiss()
                cleanupAndFinish()
            }
        }
    }

    /**
     * S0166 §2 Step 0 (extracted by S0202): unknown-host NoMediaFound escalation. Invoked
     * from the WorkInfo observer when the worker reports SUCCEEDED with result_kind
     * "NoMediaFound". Best-effort - if the watchdog fired first, the activity is gone and
     * the foreground notification's "Sign in" path is the user's remaining route.
     *
     * S0170 BUG-1 invariants preserved: fires at most once per Activity instance
     * (authOfferShown), skips on isAuthRetry, skips when accountId != null, skips when
     * the host is dismissed.
     */
    private fun handleNoMediaFoundEscalation(url: String, accountId: String?, isAuthRetry: Boolean) {
        if (isAuthRetry || authOfferShown || accountId != null) {
            cleanupAndFinish()
            return
        }
        val hostForEscalation = Uri.parse(url).host.orEmpty()
        if (hostForEscalation.isBlank() || KnownAuthResources.matchHost(hostForEscalation) != null) {
            cleanupAndFinish()
            return
        }
        // S0281: google-OAuth-only hosts must not escalate to auth-offer for the same
        // reason as the share path (no cookie-return channel via CCT). Defense-in-depth
        // alongside Step 02.5 KnownAuthResources cleanup - this branch survives even if
        // a future change re-adds google entries to the known-social list.
        if (GoogleDomainMatcher.isGoogleAuthHost(Uri.parse(url))) {
            // Inform the user why we did not offer "add authorization" when the extractor
            // returned no media for a google-domain URL. authOfferShown is already true if any
            // prior path showed a dialog, so this toast is naturally one-shot per Activity.
            Toast.makeText(this, R.string.s0281_google_oauth_only_note, Toast.LENGTH_LONG).show()
            cleanupAndFinish()
            return
        }
        lifecycleScope.launch {
            val dismissed = runCatching { viewModel.isHostDismissed(hostForEscalation) }
                .onFailure { it.rethrowIfCancellation() }
                .getOrDefault(false)
            val hasActiveSession = runCatching { viewModel.hasUsableAccount(hostForEscalation) }
                .onFailure { it.rethrowIfCancellation() }
                .getOrDefault(false)
            if (!dismissed && !hasActiveSession) {
                Timber.i("unknown host NoMediaFound, escalating to auth offer: host=%s", hostForEscalation)
                offerAuthThenDownload(url, hostForEscalation, resource = null, dialogType = "initial")
            } else {
                cleanupAndFinish()
            }
        }
    }

    /**
     * S0161: batch variant - enqueues all [urls] in a single [LinkDownloadWorker] job
     * (coordinator.handleBatch handles ordering) and returns the user to the source app.
     */
    private fun processLinkAutoDownloadBatch(urls: List<String>) {
        Timber.i("ReceiveShareActivity: enqueue batch download count=%d", urls.size)
        val request = OneTimeWorkRequestBuilder<LinkDownloadWorker>()
            .setInputData(
                workDataOf(
                    LinkDownloadWorker.KEY_URLS to urls.toTypedArray(),
                    LinkDownloadWorker.KEY_DESTINATION to confirmedDestination,
                ),
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(this).enqueue(request)
        cleanupAndFinish()
    }

    // ── Destination dialog ───────────────────────────────────────────────────

    private fun showDestinationDialog() {
        receiveShareUiFactory.createDestinationDialog(
            context = dialogContext,
            sourceFiles = cachedFiles,
            sourceFolderName = getString(R.string.receive_share_source_name),
            onComplete = { cleanupAndFinish() },
            onSelectFolderClicked = { _, _, _ ->
                folderPickerActive = true
                folderPickerLauncher.launch(null)
            },
            onOperationRequested = { destination ->
                enqueueBackgroundCopy(destination.path, destination.name)
            },
        ).apply {
            onOpenLinkSettings = this@ReceiveShareActivity::openIncomingLinkSettings
                .takeIf { linksSkippedByDisabledDownload }
            setOnDismissListener {
                // Guard: when "Select Folder" was clicked, the picker is active - skip cleanup here.
                // S1370: the dialog also dismisses itself the moment it hands the destination back, so
                // a background order in flight must keep the screen alive until the order is accepted.
                if (!folderPickerActive && !backgroundOrderInFlight) cleanupAndFinish()
            }
            show()
        }
    }

    // The share screen runs in the sender's task; without a new task Settings would stay stacked inside
    // the other app after this screen finishes.
    private fun openIncomingLinkSettings() {
        startActivity(
            SettingsActivity.openIncomingLinksSectionIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    // ── Background copy handoff ──────────────────────────────────────────────

    /**
     * S1370: the single order path for both destination branches. The screen finishes as soon as the
     * work is enqueued, so the staged files must not be deleted here - the worker owns them from this
     * point on and purges them on every terminal outcome.
     */
    private fun enqueueBackgroundCopy(destinationPath: String, destinationName: String) {
        val files = cachedFiles
        if (files.isEmpty()) {
            cleanupAndFinish()
            return
        }
        val sourceName = getString(R.string.receive_share_source_name)
        backgroundOrderInFlight = true
        // Claimed before the enqueue, not after it: Back during the in-flight window reaches onDestroy,
        // whose best-effort cleanup would otherwise delete the sources the accepted work is about to read.
        stagedSourcesHandedOff = true
        // The application scope, not lifecycleScope: the enqueue must complete even if the user leaves
        // while WorkManager is still writing the request.
        applicationScope.launch(Dispatchers.IO) {
            // Built here and not above: the per-file length() and the lazy tempDir (created on first read)
            // touch the file system, which is what StrictMode flagged on the main thread.
            val request = BrowseFileTransferRequest(
                operationType = FileOperationType.COPY,
                sourceResourceId = -1L,
                sourceResourceName = sourceName,
                sourceCredentialsId = null,
                currentBrowsePath = null,
                destinationPath = destinationPath,
                destinationName = destinationName,
                overwriteFiles = false,
                sources = files.map {
                    BrowseFileTransferSource(
                        path = it.absolutePath,
                        displayName = it.name,
                        size = it.length(),
                        isDirectory = false,
                    )
                },
                sourcesOwnedByOperation = true,
                stagingDirectoryPath = tempDir.absolutePath,
            )
            val result = browseTransferCoordinator.enqueueIfIdle(request)
            withContext(Dispatchers.Main) {
                backgroundOrderInFlight = false
                when (result) {
                    is BrowseFileTransferCoordinator.EnqueueResult.Enqueued -> {
                        Timber.i("ReceiveShareActivity: background copy enqueued workId=%s", result.workId)
                        cleanupAndFinish()
                    }
                    is BrowseFileTransferCoordinator.EnqueueResult.ActiveAlreadyRunning -> {
                        // Ownership was never transferred, so this screen owns the staged files again.
                        stagedSourcesHandedOff = false
                        if (isFinishing || isDestroyed) {
                            // The user already left, so nobody will retry - drop the staging directory
                            // rather than leave an ownerless copy of the shared files in the cache.
                            deleteCachedFilesAsync("order-refused")
                            return@withContext
                        }
                        // Keep the screen alive: the accepted files are only reachable from here, so
                        // finishing on a refused order would drop them with nothing to retry from.
                        Toast.makeText(
                            this@ReceiveShareActivity,
                            R.string.browse_transfer_already_running,
                            Toast.LENGTH_LONG,
                        ).show()
                        showDestinationDialog()
                    }
                }
            }
        }
    }

    // ── SAF folder copy ──────────────────────────────────────────────────────

    private fun copyToSafFolder(treeUri: Uri) {
        lifecycleScope.launch {
            // Taking the persistable grant and resolving the tree are binder + provider calls, so they
            // stay off the main thread even though the copy itself has moved to the worker.
            val folderName = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                    val tree = DocumentFile.fromTreeUri(this@ReceiveShareActivity, treeUri)
                        ?: error("Cannot access selected folder")
                    tree.name.orEmpty()
                }.onFailure { Timber.e(it, "ReceiveShareActivity: SAF folder not usable") }.getOrNull()
            }

            if (folderName == null) {
                Toast.makeText(
                    this@ReceiveShareActivity,
                    getString(R.string.receive_share_copy_to_folder_failed),
                    Toast.LENGTH_LONG
                ).show()
                cleanupAndFinish()
                return@launch
            }

            enqueueBackgroundCopy(
                destinationPath = treeUri.toString(),
                destinationName = folderName.ifBlank { getString(R.string.receive_share_source_name) },
            )
        }
    }

    // ── Lifecycle helpers ────────────────────────────────────────────────────

    private fun showLoadingDialog(): AlertDialog {
        val dialog = MaterialAlertDialogBuilder(this)
            .setMessage(R.string.receive_share_preparing)
            .setCancelable(false)
            .create()
        dialog.showBoundToHost(this@ReceiveShareActivity)
        return dialog
    }

    private fun cleanupAndFinish() {
        if (isFinishTriggered) return
        isFinishTriggered = true
        deleteCachedFilesAsync("finish")
        finish()
    }

    /**
     * The deletes must outlive this Activity: [cleanupAndFinish] calls `finish()` immediately after,
     * and [onDestroy] runs past `super.onDestroy()`, which has already cancelled `lifecycleScope`.
     * The explicit dispatcher is redundant at runtime - the application scope is already IO-backed -
     * but MainThreadIoDetector only recognises confinement from a resolvable dispatcher argument.
     * Snapshotting into locals keeps the coroutine from retaining the destroyed Activity, and the
     * empty check keeps the lazy `tempDir` from creating a directory just to delete it.
     */
    private fun deleteCachedFilesAsync(reason: String) {
        // Logged before the hand-off guard below: which of the three terminal paths asked for the
        // cleanup, and whether it actually ran, is the whole diagnostic when staged files linger.
        Timber.d("ReceiveShareActivity.deleteCachedFilesAsync reason=%s handedOff=%s", reason, stagedSourcesHandedOff)
        // S1370: once the transfer work owns the staged files, deleting them here would pull the
        // sources out from under a copy that is still running.
        if (stagedSourcesHandedOff) {
            return
        }
        val files = cachedFiles
        if (files.isEmpty()) return
        val dir = tempDir
        applicationScope.launch(Dispatchers.IO) {
            files.forEach { it.delete() }
            dir.delete()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        // Best-effort cleanup if Activity is killed before cleanupAndFinish() runs
        if (!isFinishTriggered) deleteCachedFilesAsync("destroy")
    }

    /**
     * S0200 - host-aware router. Google-domain URLs go to Chrome Custom Tabs; everything else
     * keeps the legacy WebView flow. CCT-unavailable triggers the refusal dialog.
     */
    private fun openAuthFlow(url: String, tag: String) {
        try {
            googleDomainBrowserLauncher.routeAuthUrl(this, url) { fallbackUrl ->
                WebViewAuthDialogFragment.newInstance(fallbackUrl).show(supportFragmentManager, tag)
            }
        } catch (e: CctUnavailableException) {
            Timber.w(e, "ReceiveShareActivity: CCT unavailable for url=%s", url)
            showCctUnavailableDialog { openAuthFlow(url, tag) }
        }
    }

    private fun showCctUnavailableDialog(onRetry: () -> Unit) {
        MaterialAlertDialogBuilder(dialogContext)
            .setTitle(R.string.s0200_cct_unavailable_title)
            .setMessage(R.string.s0200_cct_unavailable_message)
            .setPositiveButton(R.string.s0200_cct_unavailable_retry) { _, _ ->
                if (cctChecker.isAvailable()) onRetry() else showCctUnavailableDialog(onRetry)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(this@ReceiveShareActivity)
    }
}
