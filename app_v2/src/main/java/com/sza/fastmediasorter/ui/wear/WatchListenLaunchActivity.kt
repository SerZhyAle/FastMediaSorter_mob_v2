package com.sza.fastmediasorter.ui.wear

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.core.ui.ProgramScreenGuardManager
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.service.WatchListenSessionManager
import com.sza.fastmediasorter.service.WearListenState
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * S2881 - transparent, no-UI trampoline every "listen to the watch" surface targets.
 *
 * Pillar B: the call starts work rather than opening an interface. Sending the Data Layer command
 * needs no foreground service of its own - a visible Activity start is enough, the watch's answer
 * is received by [com.sza.fastmediasorter.service.PhoneWearListenerService], which the system wakes
 * on its own, and playback binds to the media service that already exists.
 *
 * Two actions, one rule: the plain action starts a session and no-ops while one runs (a second tap
 * on a menu item, a panel tile or a launcher shortcut never restarts), and the widget's toggle
 * action stops the active session instead - the widget's tap must end what it shows running.
 * Every branch is terminal and calls finish(); no content view is ever set, so nothing is drawn.
 */
@AndroidEntryPoint
class WatchListenLaunchActivity : AppCompatActivity() {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject lateinit var sessionManager: WatchListenSessionManager

    @Inject lateinit var programScreenGuard: ProgramScreenGuardManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val record = intent?.getBooleanExtra(EXTRA_RECORD, false) ?: false
        val stopsRunningSession =
            intent?.action == ACTION_TOGGLE && sessionManager.listenState.value !is WearListenState.Idle
        if (stopsRunningSession) {
            sessionManager.stop()
            finish()
            return
        }
        // S4544: only a start waits for the companion's switch, so a running session can always be stopped.
        programScreenGuard.admit(this, InternalRouteCatalog.KEY_WATCH_LISTEN) {
            sessionManager.start(record = record, announce = true)
            showSessionCaption()
            finish()
        }
    }

    /** This screen draws nothing, so a toast is the only sign that the request left the phone. */
    private fun showSessionCaption() {
        val caption = when (sessionManager.listenState.value) {
            WearListenState.Awaiting -> R.string.wear_listen_caption_waiting
            is WearListenState.Listening -> R.string.wear_listen_caption_listening
            is WearListenState.Idle -> return
        }
        Toast.makeText(this, caption, Toast.LENGTH_LONG).show()
    }

    companion object {
        const val ACTION_LISTEN_TO_WATCH = "com.sza.fastmediasorter.action.LISTEN_TO_WATCH"

        /** S2881: the widget's action - stop the running session or start one, never a restart. */
        const val ACTION_TOGGLE = "com.sza.fastmediasorter.action.LISTEN_TOGGLE"

        const val EXTRA_RECORD = "extra_record"

        /**
         * The single factory for the screen-less listen entry. NEW_TASK because every caller (a pinned
         * shortcut, a launcher tile, a widget button) starts this from outside an Activity task of ours.
         *
         * The action is not optional: a shortcut Intent without one makes ShortcutInfo.Builder.build()
         * throw `intent's action must be set` (found on device for the stream entry, S1471).
         */
        fun createIntent(context: Context, record: Boolean): Intent =
            Intent(context, WatchListenLaunchActivity::class.java).apply {
                action = ACTION_LISTEN_TO_WATCH
                putExtra(EXTRA_RECORD, record)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
    }
}
