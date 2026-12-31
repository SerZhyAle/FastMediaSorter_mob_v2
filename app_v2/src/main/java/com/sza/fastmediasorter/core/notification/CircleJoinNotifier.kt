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
import com.sza.fastmediasorter.domain.usecase.exchange.ManagePersonalDevicesUseCase
import com.sza.fastmediasorter.ui.exchange.MyDevicesActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** One newly joined peer device queued for coalesced personal-mode notification display. */
data class JoinedCircleDeviceNotice(
    val entryIdentity: String,
    val deviceId: String,
    val deviceName: String,
)

/** Resolved notification payload produced by [CircleJoinNoticeCoalescer]. */
sealed interface CoalescedJoinNotice {
    val devices: List<JoinedCircleDeviceNotice>
    val computerNames: List<String>

    data class Single(
        val device: JoinedCircleDeviceNotice,
        val computerName: String = ManagePersonalDevicesUseCase.extractComputerName(device.deviceName),
    ) : CoalescedJoinNotice {
        override val devices: List<JoinedCircleDeviceNotice> get() = listOf(device)
        override val computerNames: List<String> get() = listOf(computerName)
    }

    data class Multiple(
        val count: Int,
        override val devices: List<JoinedCircleDeviceNotice>,
        override val computerNames: List<String> = extractDistinctComputers(devices),
    ) : CoalescedJoinNotice
}

internal fun extractDistinctComputers(devices: List<JoinedCircleDeviceNotice>): List<String> {
    val seen = LinkedHashSet<String>()
    val result = mutableListOf<String>()
    for (device in devices) {
        val computer = ManagePersonalDevicesUseCase.extractComputerName(device.deviceName)
            .ifBlank { device.deviceId }
        if (seen.add(computer.lowercase(Locale.ROOT))) {
            result += computer
        }
    }
    return result
}

internal fun formatJoinNoticeBody(
    notice: CoalescedJoinNotice,
    singleTemplate: (String) -> String,
    multipleTemplate: (Int) -> String,
): String = if (notice.computerNames.size <= 1) {
    singleTemplate(notice.computerNames.firstOrNull().orEmpty())
} else {
    "${multipleTemplate(notice.computerNames.size)}\n${notice.computerNames.joinToString(", ")}"
}

/**
 * Pure coalescing state machine for quiet join notifications (`WINDOW.md` 0.42 section 4a, P22).
 * Deduplicates by `(entryIdentity, deviceId)`, groups wording by computer name, and chooses
 * the action by device-record count (Remove only for 1 record, Show for 2+ records).
 */
class CircleJoinNoticeCoalescer {
    private val pending = LinkedHashMap<String, JoinedCircleDeviceNotice>()

    @Synchronized
    fun record(entryIdentity: String, deviceId: String, deviceName: String): CoalescedJoinNotice {
        val key = "$entryIdentity|$deviceId"
        val cleanName = deviceName.trim().ifEmpty { deviceId }
        pending[key] = JoinedCircleDeviceNotice(entryIdentity, deviceId, cleanName)
        return snapshotLocked()
    }

    @Synchronized
    fun recordAll(items: List<JoinedCircleDeviceNotice>): CoalescedJoinNotice? {
        for (item in items) {
            val key = "${item.entryIdentity}|${item.deviceId}"
            val cleanName = item.deviceName.trim().ifEmpty { item.deviceId }
            pending[key] = item.copy(deviceName = cleanName)
        }
        return if (pending.isEmpty()) null else snapshotLocked()
    }

    @Synchronized
    fun remove(entryIdentity: String, deviceId: String): CoalescedJoinNotice? {
        pending.remove("$entryIdentity|$deviceId")
        return if (pending.isEmpty()) null else snapshotLocked()
    }

    @Synchronized
    fun clear() {
        pending.clear()
    }

    @Synchronized
    fun pendingCount(): Int = pending.size

    private fun snapshotLocked(): CoalescedJoinNotice {
        val items = pending.values.toList()
        return if (items.size == 1) {
            CoalescedJoinNotice.Single(items.first())
        } else {
            CoalescedJoinNotice.Multiple(items.size, items, extractDistinctComputers(items))
        }
    }
}

/**
 * Posts quiet personal-mode join notifications (`WINDOW.md` 0.42 section 4a):
 * - Single device record: computer name with `notice-device-added-remove` opening confirmation in My devices.
 * - Multiple device records (including two programs on one computer): `notice-devices-added-show` opening My devices.
 * - Same-device family program join: `notice-same-pc-joined` with `notice-same-pc-undo` ("Undo").
 */
@Singleton
class CircleJoinNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val coalescer = CircleJoinNoticeCoalescer()

    @SuppressLint("MissingPermission")
    fun notifyDeviceJoined(entryIdentity: String, deviceId: String, deviceName: String): Boolean {
        val notice = coalescer.record(entryIdentity, deviceId, deviceName)
        return postCoalesced(notice)
    }

    @SuppressLint("MissingPermission")
    fun notifyDevicesJoined(devices: List<JoinedCircleDeviceNotice>): Boolean =
        devices.isNotEmpty() && coalescer.recordAll(devices)?.let(::postCoalesced) == true

    @SuppressLint("MissingPermission")
    fun notifySameDeviceJoined(entryIdentity: String, deviceId: String, programName: String): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        ensureChannel()
        val text = context.getString(R.string.notice_same_pc_joined, programName)
        val undoIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_UNDO_SAME_DEVICE,
            CircleJoinNoticeReceiver.undoSameDeviceIntent(context, entryIdentity, deviceId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(context.getString(R.string.exchange_devices_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openMyDevicesIntent(REQUEST_OPEN_SAME_DEVICE))
            .addAction(0, context.getString(R.string.notice_same_pc_undo), undoIntent)
            .setAutoCancel(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        return runCatching { manager.notify(NotificationIds.CIRCLE_SAME_DEVICE_JOINED, builder.build()) }
            .onFailure { Timber.i(it, "CircleJoinNotifier: same-device join notice suppressed") }
            .isSuccess
    }

    /** Clears pending coalesced join state and cancels the join notice (e.g. when My devices opens). */
    fun clearPending() {
        coalescer.clear()
        NotificationManagerCompat.from(context).cancel(NotificationIds.CIRCLE_DEVICE_JOINED)
    }

    fun onDeviceRemovedFromNotice(entryIdentity: String, deviceId: String) {
        val remaining = coalescer.remove(entryIdentity, deviceId)
        if (remaining == null) {
            NotificationManagerCompat.from(context).cancel(NotificationIds.CIRCLE_DEVICE_JOINED)
        } else {
            postCoalesced(remaining)
        }
    }

    fun cancelSameDeviceNotice() {
        NotificationManagerCompat.from(context).cancel(NotificationIds.CIRCLE_SAME_DEVICE_JOINED)
    }

    @SuppressLint("MissingPermission")
    private fun postCoalesced(notice: CoalescedJoinNotice): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        ensureChannel()
        val body = formatJoinNoticeBody(
            notice = notice,
            singleTemplate = { name -> context.getString(R.string.notice_device_added, name) },
            multipleTemplate = { count -> context.getString(R.string.notice_devices_added, count) },
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(context.getString(R.string.exchange_devices_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openMyDevicesIntent(REQUEST_OPEN_MY_DEVICES))
            .setAutoCancel(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (notice is CoalescedJoinNotice.Single) {
            val confirmRemoveIntent = PendingIntent.getActivity(
                context,
                REQUEST_REMOVE_DEVICE,
                MyDevicesActivity.createConfirmNoticeRemoveIntent(
                    context = context,
                    entryIdentity = notice.device.entryIdentity,
                    deviceId = notice.device.deviceId,
                    deviceName = notice.device.deviceName,
                ),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, context.getString(R.string.notice_device_added_remove), confirmRemoveIntent)
        } else {
            builder.addAction(
                0,
                context.getString(R.string.notice_devices_added_show),
                openMyDevicesIntent(REQUEST_OPEN_MY_DEVICES_SHOW),
            )
        }

        return runCatching { manager.notify(NotificationIds.CIRCLE_DEVICE_JOINED, builder.build()) }
            .onFailure { Timber.i(it, "CircleJoinNotifier: coalesced join notice suppressed") }
            .isSuccess
    }

    private fun openMyDevicesIntent(requestCode: Int): PendingIntent {
        val intent = Intent(context, MyDevicesActivity::class.java).apply {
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
                context.getString(R.string.circle_join_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            },
        )
    }

    companion object {
        const val CHANNEL_ID = "circle_device_joined"
        private const val REQUEST_OPEN_MY_DEVICES = 42180
        private const val REQUEST_OPEN_MY_DEVICES_SHOW = 42181
        private const val REQUEST_REMOVE_DEVICE = 42182
        private const val REQUEST_OPEN_SAME_DEVICE = 42183
        private const val REQUEST_UNDO_SAME_DEVICE = 42184
    }
}
