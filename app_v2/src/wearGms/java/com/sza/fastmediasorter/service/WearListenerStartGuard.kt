package com.sza.fastmediasorter.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.NotificationIcons
import com.sza.fastmediasorter.core.notification.NotificationIds
import timber.log.Timber

private const val CHANNEL_ID = "wear_listener_start_guard"

/**
 * Answers a start command sent to an exported service that only expects to be bound.
 *
 * Any app can call `startForegroundService` on it, and the platform kills this process when no
 * `startForeground()` follows in time, so the call is made and the notification withdrawn at once.
 */
internal object WearListenerStartGuard {

    fun answerAndStop(service: Service, startId: Int) {
        try {
            enterForeground(service)
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            Timber.i("Start command on the bind-only wear listener answered")
        } catch (e: IllegalStateException) {
            // A plain start from the background may not go foreground, and it owes the platform nothing.
            Timber.w(e, "Foreground start of the wear listener was refused")
        } catch (e: SecurityException) {
            Timber.w(e, "Foreground start of the wear listener was not permitted")
        }
        service.stopSelf(startId)
    }

    private fun enterForeground(service: Service) {
        val notification = buildNotification(service)
        // targetSdk 34+ rejects a typeless foreground start, and shortService needs no type permission.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            service.startForeground(
                NotificationIds.WEAR_LISTENER_START_GUARD,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            )
        } else {
            service.startForeground(NotificationIds.WEAR_LISTENER_START_GUARD, notification)
        }
    }

    private fun buildNotification(service: Service): Notification {
        val name = service.getString(R.string.wear_listener_guard_channel_name)
        val manager = service.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_MIN)
            )
        }
        return NotificationCompat.Builder(service, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(name)
            .build()
    }
}
