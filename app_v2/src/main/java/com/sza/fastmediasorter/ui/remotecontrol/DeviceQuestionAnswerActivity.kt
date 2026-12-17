package com.sza.fastmediasorter.ui.remotecontrol

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.core.notification.DeviceQuestionNotifier
import com.sza.fastmediasorter.core.notification.DeviceQuestionReceiver
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionChoice
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * A tap on a question option while lock-screen answering is off (REMOTE-CONTROL rule 30). The system unlocks
 * before it starts an activity from a notification button; should the phone still be locked, the unlock prompt
 * is asked for here, and the manager refuses the answer until the keyguard is gone.
 */
@AndroidEntryPoint
class DeviceQuestionAnswerActivity : AppCompatActivity() {
    @Inject
    lateinit var questions: DeviceQuestionManager

    @Inject
    lateinit var notifier: DeviceQuestionNotifier

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra(DeviceQuestionReceiver.EXTRA_TOKEN)
        val index = intent.getIntExtra(DeviceQuestionReceiver.EXTRA_INDEX, -1)
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        when {
            token == null -> finish()
            keyguard.isKeyguardLocked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                keyguard.requestDismissKeyguard(this, unlockThenAnswer(token, index))
            else -> answer(token, index)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun unlockThenAnswer(token: String, index: Int) = object : KeyguardManager.KeyguardDismissCallback() {
        override fun onDismissSucceeded() = answer(token, index)

        override fun onDismissCancelled() = finish()

        override fun onDismissError() = finish()
    }

    private fun answer(token: String, index: Int) {
        val locked = (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        lifecycleScope.launch {
            if (questions.choose(token, index, locked) == DeviceQuestionChoice.GONE) notifier.removeStale(token)
            finish()
        }
    }

    companion object {
        fun intent(context: Context, token: String, index: Int): Intent =
            Intent(context, DeviceQuestionAnswerActivity::class.java)
                .putExtra(DeviceQuestionReceiver.EXTRA_TOKEN, token)
                .putExtra(DeviceQuestionReceiver.EXTRA_INDEX, index)
    }
}
