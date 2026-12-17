package com.sza.fastmediasorter.core.notification

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestion
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionPresenter
import com.sza.fastmediasorter.ui.remotecontrol.DeviceQuestionAnswerActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The notification of a `device ask` question (REMOTE-CONTROL rule 30). A standard notification shows at most
 * three actions, so the expanded view is a custom layout with four direct buttons. With lock-screen answering off,
 * every button starts [DeviceQuestionAnswerActivity], which the system launches only after the person unlocks,
 * and the locked screen shows a redacted public version; with it on, a button goes to [DeviceQuestionReceiver].
 */
@Singleton
class DeviceQuestionNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : DeviceQuestionPresenter {

    override fun canShow(): Boolean {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        return granted && NotificationManagerCompat.from(context).areNotificationsEnabled() && channelEnabled()
    }

    override fun show(question: DeviceQuestion, allowLockScreen: Boolean): Boolean {
        val sender = question.senderProduct?.let { "${question.senderName} ($it)" } ?: question.senderName
        val title = context.getString(R.string.device_question_title, sender)
        val expanded = RemoteViews(context.packageName, R.layout.notification_device_question).apply {
            setTextViewText(R.id.textDeviceQuestionSender, title)
            setTextViewText(R.id.textDeviceQuestionText, question.question)
            OPTION_VIEWS.forEachIndexed { index, viewId ->
                val option = question.options.getOrNull(index)
                setViewVisibility(viewId, if (option == null) View.GONE else View.VISIBLE)
                if (option != null) {
                    setTextViewText(viewId, option)
                    setOnClickPendingIntent(viewId, choiceIntent(question, index, allowLockScreen))
                }
            }
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(title)
            .setContentText(question.question)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomBigContentView(expanded)
            .setCustomHeadsUpContentView(expanded)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(true)
            .setDeleteIntent(dismissIntent(question))
            .setVisibility(
                if (allowLockScreen) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_PRIVATE,
            )
            .setPublicVersion(publicVersion())
            .build()
        return post(idOf(question), notification)
    }

    override fun remove(question: DeviceQuestion) {
        NotificationManagerCompat.from(context).cancel(idOf(question))
    }

    /** A tap on a notification of a question this process no longer holds only clears it. */
    fun removeStale(token: String) {
        NotificationManagerCompat.from(context).cancel(idOf(token))
    }

    private fun post(id: Int, notification: Notification): Boolean = try {
        NotificationManagerCompat.from(context).notify(id, notification)
        true
    } catch (error: SecurityException) {
        Timber.i(error, "DeviceQuestionNotifier: post refused, POST_NOTIFICATIONS not granted")
        false
    }

    private fun publicVersion(): Notification = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(NotificationIcons.STATUS_BAR)
        .setContentTitle(context.getString(R.string.device_question_public_title))
        .setContentText(context.getString(R.string.device_question_public_text))
        .build()

    private fun choiceIntent(question: DeviceQuestion, index: Int, allowLockScreen: Boolean): PendingIntent {
        // One request code per question and option keeps every button's extras its own.
        val requestCode = idOf(question) * REQUEST_CODES_PER_QUESTION + index
        return if (allowLockScreen) {
            PendingIntent.getBroadcast(
                context,
                requestCode,
                DeviceQuestionReceiver.choiceIntent(context, question.token, index),
                FLAGS,
            )
        } else {
            PendingIntent.getActivity(
                context,
                requestCode,
                DeviceQuestionAnswerActivity.intent(context, question.token, index)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                FLAGS,
            )
        }
    }

    private fun dismissIntent(question: DeviceQuestion): PendingIntent = PendingIntent.getBroadcast(
        context,
        idOf(question) * REQUEST_CODES_PER_QUESTION + DISMISS_SLOT,
        DeviceQuestionReceiver.dismissIntent(context, question.token),
        FLAGS,
    )

    private fun idOf(question: DeviceQuestion): Int = idOf(question.token)

    private fun idOf(token: String): Int = NotificationIds.slotIn(NotificationIds.DEVICE_QUESTION, token.hashCode())

    private fun channelEnabled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = manager.getNotificationChannel(CHANNEL_ID) ?: NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.device_question_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE }.also(manager::createNotificationChannel)
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    private companion object {
        const val CHANNEL_ID = "device_question"
        const val REQUEST_CODES_PER_QUESTION = 8
        const val DISMISS_SLOT = 7
        const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val OPTION_VIEWS = listOf(
            R.id.btnDeviceQuestionOption1,
            R.id.btnDeviceQuestionOption2,
            R.id.btnDeviceQuestionOption3,
            R.id.btnDeviceQuestionOption4,
        )
    }
}
