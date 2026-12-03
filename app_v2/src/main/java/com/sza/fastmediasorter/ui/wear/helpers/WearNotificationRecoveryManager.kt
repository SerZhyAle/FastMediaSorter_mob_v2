package com.sza.fastmediasorter.ui.wear.helpers

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.permissions.PermissionGrantIntentFactory
import com.sza.fastmediasorter.databinding.ActivityWearCompanionBinding
import com.sza.fastmediasorter.domain.model.PermissionTask
import com.sza.fastmediasorter.ui.common.permissions.permissionRationaleShort
import timber.log.Timber
import javax.inject.Inject

/**
 * S5161: says in the companion window that the phone cannot announce what the watch sends, and keeps a
 * way back for as long as that stays true.
 *
 * The watch receivers that decline a report run in a listener service with no Activity, so none of them
 * can ask for the permission. This window is the phone's watch surface, so it asks for them.
 */
class WearNotificationRecoveryManager @Inject constructor(
    private val intentFactory: PermissionGrantIntentFactory,
) {

    // After a refusal the system may drop the next request without drawing anything, so the button
    // moves to the settings screen instead of offering a prompt that might never appear.
    private var promptRefused = false

    /** Registers the permission launcher, so it must run from the activity's `onCreate`. */
    fun bind(activity: ComponentActivity, binding: ActivityWearCompanionBinding) {
        val savedState = activity.savedStateRegistry
        promptRefused = savedState.consumeRestoredStateForKey(STATE_KEY)?.getBoolean(STATE_REFUSED) == true
        savedState.registerSavedStateProvider(STATE_KEY) { bundleOf(STATE_REFUSED to promptRefused) }
        val launcher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            promptRefused = !granted
            render(activity, binding)
        }
        binding.wearNotificationNoticeText.text = activity.permissionRationaleShort(
            Manifest.permission.POST_NOTIFICATIONS,
            PermissionTask.WATCH_NOTICES,
        )
        binding.wearNotificationNoticeAction.setOnClickListener {
            if (canPrompt(activity)) {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openSettings(activity)
            }
        }
        // Resume covers the return from system settings, which reports no result of its own.
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) = render(activity, binding)
        })
    }

    private fun render(context: Context, binding: ActivityWearCompanionBinding) {
        // The same question the watch receivers ask before they decline what the watch sent.
        binding.wearNotificationNotice.isVisible = !NotificationManagerCompat.from(context).areNotificationsEnabled()
        binding.wearNotificationNoticeAction.setText(
            if (canPrompt(context)) R.string.grant_permission else R.string.wear_notification_notice_open_settings,
        )
    }

    private fun canPrompt(context: Context): Boolean =
        !promptRefused &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED

    private fun openSettings(activity: Activity) {
        if (!tryStart(activity, intentFactory.notificationSettingsIntent())) {
            tryStart(activity, intentFactory.appDetailsIntent())
        }
    }

    private fun tryStart(activity: Activity, intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        Timber.w(e, "Wear notification recovery: no system screen for %s", intent.action)
        false
    }

    private companion object {
        const val STATE_KEY = "wear_notification_recovery"
        const val STATE_REFUSED = "prompt_refused"
    }
}
