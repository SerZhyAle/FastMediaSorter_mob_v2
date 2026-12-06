package com.sza.fastmediasorter.ui.share.helpers

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.worker.LinkDownloadWorker
import timber.log.Timber

/**
 * S5241: fetches the links another app sent when the person gave standing consent - no confirmation,
 * no sign-in offer and no progress window. A short toast says the download started; the worker's own
 * notification reports the result and carries the "Sign in" action when a site refuses.
 *
 * SYSTEM-SHARING 0.2 rule 6: standing consent covers downloading only - never opening, executing
 * or importing what was fetched. Passes [LinkDownloadWorker.KEY_STANDING_CONSENT] so the worker
 * skips the foreground auto-open bus while keeping explicit user-tapped notifications intact.
 *
 * No destination is passed, so the worker saves into the resource set in settings, or Downloads.
 */
class SilentLinkDownloadStarter(
    private val context: Context,
    private val accountIdForHost: suspend (String) -> String?,
) {

    suspend fun start(urls: List<String>, singleWorkName: String) {
        val workManager = WorkManager.getInstance(context)
        if (urls.size == 1) {
            val url = urls.first()
            val request = OneTimeWorkRequestBuilder<LinkDownloadWorker>()
                .setInputData(
                    workDataOf(
                        LinkDownloadWorker.KEY_URL to url,
                        LinkDownloadWorker.KEY_ACCOUNT_ID to savedAccount(url),
                        LinkDownloadWorker.KEY_STANDING_CONSENT to true,
                    ),
                )
                .build()
            workManager.enqueueUniqueWork(singleWorkName, ExistingWorkPolicy.KEEP, request)
        } else {
            val request = OneTimeWorkRequestBuilder<LinkDownloadWorker>()
                .setInputData(
                    workDataOf(
                        LinkDownloadWorker.KEY_URLS to urls.toTypedArray(),
                        LinkDownloadWorker.KEY_STANDING_CONSENT to true,
                    ),
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            workManager.enqueue(request)
        }
        Timber.i("SilentLinkDownloadStarter: enqueued without confirmation count=%d", urls.size)
        Toast.makeText(context, R.string.link_download_notif_title_downloading, Toast.LENGTH_SHORT).show()
    }

    // The most recently used saved account of the site, taken silently: a picker would be a question.
    private suspend fun savedAccount(url: String): String? {
        val host = Uri.parse(url).host.orEmpty()
        if (host.isBlank()) return null
        return runCatching { accountIdForHost(host) }
            .onFailure { it.rethrowIfCancellation() }
            .getOrNull()
    }
}
