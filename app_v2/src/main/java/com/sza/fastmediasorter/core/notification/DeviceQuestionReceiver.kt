package com.sza.fastmediasorter.core.notification

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionChoice
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Dismissal of a question notification, and a tap on an option while lock-screen answering is on. The manager
 * re-reads the toggle and the keyguard here, so a toggle turned off after posting still requires unlocking.
 */
@AndroidEntryPoint
class DeviceQuestionReceiver : BroadcastReceiver() {
    @Inject
    lateinit var questions: DeviceQuestionManager

    @Inject
    lateinit var notifier: DeviceQuestionNotifier

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: return
        val locked = (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        val pending = goAsync()
        applicationScope.launch {
            try {
                if (intent.action == ACTION_DISMISS) {
                    questions.dismiss(token)
                } else {
                    val choice = questions.choose(token, intent.getIntExtra(EXTRA_INDEX, -1), locked)
                    if (choice == DeviceQuestionChoice.GONE) notifier.removeStale(token)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val ACTION_CHOOSE = "com.sza.fastmediasorter.action.DEVICE_QUESTION_CHOOSE"
        private const val ACTION_DISMISS = "com.sza.fastmediasorter.action.DEVICE_QUESTION_DISMISS"
        const val EXTRA_TOKEN = "device_question_token"
        const val EXTRA_INDEX = "device_question_index"

        fun choiceIntent(context: Context, token: String, index: Int): Intent =
            Intent(context, DeviceQuestionReceiver::class.java)
                .setAction(ACTION_CHOOSE)
                .putExtra(EXTRA_TOKEN, token)
                .putExtra(EXTRA_INDEX, index)

        fun dismissIntent(context: Context, token: String): Intent =
            Intent(context, DeviceQuestionReceiver::class.java)
                .setAction(ACTION_DISMISS)
                .putExtra(EXTRA_TOKEN, token)
    }
}
