package com.sza.fastmediasorter.data.wear

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.NotificationIcons
import com.sza.fastmediasorter.core.notification.NotificationIds
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.domain.model.WearFileReceiveOutcome
import com.sza.fastmediasorter.domain.model.WearFileReceiveResult
import com.sza.fastmediasorter.domain.model.WearFileTransferMetadata
import com.sza.fastmediasorter.ui.browse.BrowseActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * FMSAND-5970: says that a file from the watch is now on this phone, and leads to it.
 *
 * The watch reports "sent" on its own screen; without this the phone stores the file and nothing
 * on it points there.
 */
@Singleton
class WearReceivedFileNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context
) {

    /**
     * Announces a transfer that was saved here. A transfer carrying a "Send to.." errand has its own
     * notification, and a queued upload is reported by its worker.
     */
    // S3155: the enabled check plus the runCatching around the post cover a revoked permission; lint
    // accepts neither.
    @SuppressLint("MissingPermission")
    fun notifyReceived(declaration: WearFileTransferMetadata?, result: WearFileReceiveResult) {
        val savedPath = result.savedPath
        val manager = NotificationManagerCompat.from(context)
        val announceable = result.outcome == WearFileReceiveOutcome.SAVED &&
            declaration?.sendToReceiverId.isNullOrBlank() &&
            manager.areNotificationsEnabled()
        if (!announceable || savedPath.isNullOrEmpty()) return

        val localized = LocaleHelper.applyLocale(context)
        val fileName = savedPath.substringAfterLast('/')
        ensureChannel(localized)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(localized.getString(R.string.wear_received_file_notification_title))
            .setContentText(
                localized.getString(
                    R.string.wear_received_file_notification_text,
                    fileName,
                    result.destinationName.orEmpty()
                )
            )
            .setContentIntent(result.resourceId?.let { browseIntent(it, fileName) })
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching { manager.notify(NotificationIds.WEAR_RECEIVED_FILE, notification) }
            .onFailure { Timber.i(it, "Watch file arrived, its notification was suppressed") }
    }

    private fun browseIntent(resourceId: Long, fileName: String): PendingIntent =
        PendingIntent.getActivity(
            context,
            NotificationIds.WEAR_RECEIVED_FILE,
            BrowseActivity.createIntent(context, resourceId, revealFileName = fileName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun ensureChannel(localized: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                localized.getString(R.string.wear_received_file_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    private companion object {
        const val CHANNEL_ID = "wear_received_file"
    }
}
