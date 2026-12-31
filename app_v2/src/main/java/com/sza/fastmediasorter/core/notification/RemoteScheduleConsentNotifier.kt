package com.sza.fastmediasorter.core.notification

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentDetails
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentOutcome
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentPrompter
import com.sza.fastmediasorter.ui.scheduledops.RemoteScheduleConsentActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/** Active remote-schedule consent prompt shared between the notification and the Scheduled Operations screen. */
data class RemoteScheduleConsentPrompt(
    val key: Int,
    val title: String,
    val summary: String,
    val deadlineElapsedMs: Long,
) {
    fun remainingMillis(): Long = (deadlineElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
}

/**
 * Shows a 60-second consent prompt for incoming `schedule-v1` mutations (`DEVICE-EXCHANGE` 1.15 item `FT`),
 * synchronized between a high-priority notification and an in-app dialog, and clears immediately on disconnect.
 */
@Singleton
class RemoteScheduleConsentNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : RemoteScheduleConsentPrompter {

    private class Pending(val prompt: RemoteScheduleConsentPrompt) {
        val answer = CompletableDeferred<RemoteScheduleConsentOutcome>()
    }

    private val pending = AtomicReference<Pending?>(null)
    private val keys = AtomicInteger(0)
    private val visiblePrompt = MutableStateFlow<RemoteScheduleConsentPrompt?>(null)
    val prompt = visiblePrompt.asStateFlow()

    override suspend fun ask(
        details: RemoteScheduleConsentDetails,
        disconnectSignal: Flow<Unit>,
    ): RemoteScheduleConsentOutcome {
        val created = createPrompt(details)
        val deadlineWallMs = System.currentTimeMillis() + created.remainingMillis()
        val entry = Pending(created)
        pending.set(entry)
        try {
            val posted = post(entry.prompt, deadlineWallMs)
            val inAppVisible = visiblePrompt.subscriptionCount.value > 0
            return if (!posted && !inAppVisible) {
                Timber.i("RemoteScheduleConsentNotifier: prompt not shown (notifications off and screen closed)")
                RemoteScheduleConsentOutcome.DECLINED
            } else {
                visiblePrompt.value = entry.prompt
                awaitPromptOutcome(entry, posted, deadlineWallMs, disconnectSignal)
            }
        } finally {
            visiblePrompt.value = null
            pending.compareAndSet(entry, null)
            NotificationManagerCompat.from(context).cancel(idOf(entry.prompt.key))
        }
    }

    fun answer(key: Int, accepted: Boolean) {
        val entry = pending.get()?.takeIf { it.prompt.key == key } ?: return
        if (entry.prompt.remainingMillis() == 0L) return
        val outcome = if (accepted) {
            RemoteScheduleConsentOutcome.ACCEPTED
        } else {
            RemoteScheduleConsentOutcome.DECLINED
        }
        entry.answer.complete(outcome)
    }

    private suspend fun awaitPromptOutcome(
        entry: Pending,
        posted: Boolean,
        deadlineWallMs: Long,
        disconnectSignal: Flow<Unit>,
    ): RemoteScheduleConsentOutcome = withTimeoutOrNull(entry.prompt.remainingMillis()) {
        coroutineScope {
            val ticker = if (posted) {
                launch { refreshNotificationCountdown(entry.prompt, deadlineWallMs) }
            } else {
                null
            }
            val disconnectWatcher = launch {
                disconnectSignal.first()
                entry.answer.complete(RemoteScheduleConsentOutcome.DISCONNECTED)
            }
            try {
                entry.answer.await()
            } finally {
                ticker?.cancel()
                disconnectWatcher.cancel()
            }
        }
    } ?: RemoteScheduleConsentOutcome.DECLINED

    private fun createPrompt(details: RemoteScheduleConsentDetails): RemoteScheduleConsentPrompt {
        val requester = details.requesterName.ifBlank {
            context.getString(R.string.remote_schedule_consent_unknown_device)
        }
        return RemoteScheduleConsentPrompt(
            key = keys.incrementAndGet(),
            title = context.getString(R.string.remote_schedule_consent_title, requester),
            summary = details.summary,
            deadlineElapsedMs = SystemClock.elapsedRealtime() + RemoteScheduleConsentPrompter.CONSENT_WINDOW_MS,
        )
    }

    private suspend fun refreshNotificationCountdown(
        prompt: RemoteScheduleConsentPrompt,
        deadlineWallMs: Long,
    ) {
        var remaining = prompt.remainingMillis()
        var lastPostedSeconds = remainingSeconds(remaining)
        while (remaining > 0L) {
            val seconds = remainingSeconds(remaining)
            if (seconds != lastPostedSeconds && seconds > 0L) {
                if (!post(prompt, deadlineWallMs)) return
                lastPostedSeconds = seconds
            }
            delay((remaining - (seconds - 1L) * MILLIS_PER_SECOND).coerceAtLeast(1L))
            remaining = prompt.remainingMillis()
        }
    }

    @SuppressLint("MissingPermission")
    private fun post(prompt: RemoteScheduleConsentPrompt, deadlineWallMs: Long): Boolean {
        val manager = NotificationManagerCompat.from(context)
        val remainingMs = prompt.remainingMillis()
        val seconds = remainingSeconds(remainingMs)
        val canNotify = manager.areNotificationsEnabled() && channelEnabled() && seconds > 0L
        return if (!canNotify) {
            false
        } else {
            val text = listOf(
                prompt.summary,
                context.getString(R.string.remote_schedule_consent_countdown, seconds),
            ).joinToString("\n")
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(NotificationIcons.STATUS_BAR)
                .setContentTitle(prompt.title)
                .setContentText(prompt.summary)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setWhen(deadlineWallMs)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setTimeoutAfter(remainingMs)
                .setOngoing(true)
                .addAction(
                    NotificationIcons.STATUS_BAR,
                    context.getString(R.string.remote_schedule_consent_decline),
                    pendingIntent(prompt.key, accept = false),
                )
                .addAction(
                    NotificationIcons.STATUS_BAR,
                    context.getString(R.string.remote_schedule_consent_allow),
                    pendingIntent(prompt.key, accept = true),
                )
                .build()
            runCatching { manager.notify(idOf(prompt.key), notification) }
                .onFailure { Timber.i(it, "RemoteScheduleConsentNotifier: notification suppressed") }
                .isSuccess
        }
    }

    private fun remainingSeconds(remainingMs: Long): Long =
        TimeUnit.MILLISECONDS.toSeconds(remainingMs + MILLIS_PER_SECOND - 1L)

    private fun pendingIntent(key: Int, accept: Boolean): PendingIntent {
        val intent = RemoteScheduleConsentActivity.intent(context, key, accept)
        val requestCode = idOf(key) * ACTION_COUNT + if (accept) 1 else 0
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun idOf(key: Int) = NotificationIds.slotIn(NotificationIds.REMOTE_SCHEDULE_CONSENT, key)

    private fun channelEnabled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = manager.getNotificationChannel(CHANNEL_ID) ?: NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.remote_schedule_consent_channel),
            NotificationManager.IMPORTANCE_HIGH,
        ).also(manager::createNotificationChannel)
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    private companion object {
        const val CHANNEL_ID = "remote_schedule_consent"
        const val MILLIS_PER_SECOND = 1_000L
        const val ACTION_COUNT = 2
    }
}
