package com.sza.fastmediasorter.core.notification

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.main.MainActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Posts the received-files notification after `DEVICE-EXCHANGE` 1.36 `file-inbox` placement succeeds
 * (item HX), never touching the Android system clipboard.
 */
@Singleton
class ExchangeFileInboxNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    @SuppressLint("MissingPermission")
    fun notifyReceived(transferId: String, sourceDeviceName: String?, fileNames: List<String>): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (fileNames.isEmpty() || !manager.areNotificationsEnabled()) {
            return false
        }
        ensureChannel()
        val id = NotificationIds.slotIn(NotificationIds.EXCHANGE_FILE_INBOX, transferId.hashCode())
        val sender = sourceDeviceName?.takeIf(String::isNotBlank)
            ?: context.getString(R.string.exchange_cast_unknown_device)
        val title = if (fileNames.size == 1) {
            context.getString(R.string.exchange_file_inbox_received_single, sender)
        } else {
            context.getString(R.string.exchange_file_inbox_received_multiple, fileNames.size, sender)
        }
        val body = bodyText(fileNames)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openAppIntent(id))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        return runCatching { manager.notify(id, builder.build()) }
            .onFailure { Timber.i(it, "ExchangeFileInboxNotifier: notification suppressed") }
            .isSuccess
    }

    private fun bodyText(fileNames: List<String>): String = if (fileNames.size == 1) {
        context.getString(R.string.exchange_file_inbox_received_body_single, fileNames.first())
    } else {
        val preview = fileNames.take(MAX_PREVIEW_NAMES).joinToString(", ")
        val summary = if (fileNames.size > MAX_PREVIEW_NAMES) "$preview.." else preview
        context.getString(R.string.exchange_file_inbox_received_body_multiple, summary)
    }

    private fun openAppIntent(requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.exchange_file_inbox_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        )
    }

    private companion object {
        const val CHANNEL_ID = "exchange_file_inbox"
        const val MAX_PREVIEW_NAMES = 3
    }
}
