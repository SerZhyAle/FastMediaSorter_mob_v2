package com.sza.fastmediasorter.screencapture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.screencapture.RemoteScreenshotResult
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.util.showBoundToHost
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class ScreenCaptureConsentActivity : AppCompatActivity() {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject
    lateinit var consentManager: ScreenCaptureConsentManager

    @Inject
    lateinit var remotePerformer: RemoteScreenshotPerformerImpl

    private var gestureDirection: String? = null
    private var gestureZone: String? = null
    private var action: String? = null
    private var remoteCapture = false
    private var consentLaunched = false

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            // A remote request whose wait already ran out gets no capture: the verb has answered
            // failed, and no capture outlives that answer (REMOTE-CONTROL rule 26).
            if (!remoteCapture || remotePerformer.isAwaiting()) {
                ScreenCaptureService.start(
                    this,
                    result.resultCode,
                    data,
                    gestureDirection,
                    gestureZone,
                    action,
                    remoteCapture,
                )
            }
        } else if (remoteCapture) {
            // ADR-2: the system dialog is the person's own step, and its refusal is a failed
            // capture (REMOTE-CONTROL rule 26), not a decline of the request.
            remotePerformer.publish(RemoteScreenshotResult.Failed(REFUSED_MESSAGE))
            Toast.makeText(this, R.string.msg_operation_cancelled, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, R.string.msg_operation_cancelled, Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gestureDirection = intent?.getStringExtra(EXTRA_GESTURE_DIRECTION)
        gestureZone = intent?.getStringExtra(EXTRA_GESTURE_ZONE)
        action = intent?.getStringExtra(EXTRA_ACTION)
        remoteCapture = intent?.getBooleanExtra(EXTRA_REMOTE_CAPTURE, false) ?: false
        consentLaunched = savedInstanceState?.getBoolean(STATE_CONSENT_LAUNCHED) ?: false
        if (consentLaunched) return
        lifecycleScope.launch {
            maybeStartConsentFlow()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CONSENT_LAUNCHED, consentLaunched)
    }

    private suspend fun maybeStartConsentFlow() {
        // Remote capture already passed REMOTE-CONTROL rule 10 consent and opens the OS dialog
        // next, so showing the local gesture disclosure repeats what both prompts already state.
        if (remoteCapture || consentManager.isDisclosureAccepted()) {
            launchSystemConsent()
        } else {
            showDisclosureDialog()
        }
    }

    private fun showDisclosureDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.screen_capture_disclosure_title)
            .setMessage(R.string.screen_capture_disclosure_message)
            .setPositiveButton(R.string.screen_capture_disclosure_accept) { _, _ ->
                lifecycleScope.launch {
                    acceptDisclosureAndLaunchConsent()
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> declineDisclosure() }
            .setOnCancelListener { declineDisclosure() }
            .showBoundToHost(this@ScreenCaptureConsentActivity)
    }

    private fun declineDisclosure() {
        // Answered at once rather than by the verb's wait running out (ADR-2: a failed capture).
        if (remoteCapture) remotePerformer.publish(RemoteScreenshotResult.Failed(REFUSED_MESSAGE))
        finish()
    }

    private suspend fun acceptDisclosureAndLaunchConsent() {
        consentManager.markDisclosureAccepted()
        launchSystemConsent()
    }

    private fun launchSystemConsent() {
        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        if (projectionManager == null) {
            if (remoteCapture) {
                remotePerformer.publish(RemoteScreenshotResult.Failed(NO_PROJECTION_MANAGER_MESSAGE))
            }
            Toast.makeText(this, R.string.save_frame_error, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        consentLaunched = true
        consentLauncher.launch(consentIntent(projectionManager))
    }

    /**
     * Request the whole display directly on API 34+ instead of Android's "A single app" default
     * (REMOTE-CONTROL rule 26 captures the whole screen; local full-screen capture expects it too).
     */
    private fun consentIntent(manager: MediaProjectionManager): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }

    companion object {
        const val EXTRA_GESTURE_DIRECTION = "gesture_direction"
        const val EXTRA_GESTURE_ZONE = "gesture_zone"
        const val EXTRA_ACTION = "screen_capture_action"
        const val EXTRA_REMOTE_CAPTURE = "screen_capture_remote"
        private const val STATE_CONSENT_LAUNCHED = "screen_capture_consent_launched"

        // Informational only: the remote verb answers with its own message (REMOTE-CONTROL rule 26).
        private const val REFUSED_MESSAGE = "The person at the device did not allow the capture."
        private const val NO_PROJECTION_MANAGER_MESSAGE = "This device cannot capture its screen."
    }
}
