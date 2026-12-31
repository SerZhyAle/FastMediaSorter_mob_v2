package com.sza.fastmediasorter.ui.scheduledops

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.sza.fastmediasorter.core.notification.RemoteScheduleConsentNotifier
import com.sza.fastmediasorter.core.util.LocaleHelper
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Transparent target of the remote-schedule consent notification's Allow and Decline actions
 * (`DEVICE-EXCHANGE` 1.15 item `FT`). Draws no UI and closes immediately after forwarding the answer.
 */
@AndroidEntryPoint
class RemoteScheduleConsentActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject lateinit var consent: RemoteScheduleConsentNotifier

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = intent?.getIntExtra(EXTRA_KEY, NO_KEY) ?: NO_KEY
        if (key != NO_KEY) {
            val accepted = intent.getBooleanExtra(EXTRA_ACCEPT, false)
            consent.answer(key, accepted)
        }
        finish()
    }

    companion object {
        private const val EXTRA_KEY = "extra_remote_schedule_consent_key"
        private const val EXTRA_ACCEPT = "extra_remote_schedule_consent_accept"
        private const val NO_KEY = -1

        fun intent(context: Context, key: Int, accept: Boolean): Intent =
            Intent(context, RemoteScheduleConsentActivity::class.java).apply {
                putExtra(EXTRA_KEY, key)
                putExtra(EXTRA_ACCEPT, accept)
            }
    }
}
