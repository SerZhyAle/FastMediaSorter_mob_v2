package com.sza.fastmediasorter.ui.player.helpers

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import android.widget.ImageButton
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.exoplayer.ExoPlayer
import com.sza.fastmediasorter.R
import timber.log.Timber

/**
 * Manages Picture-in-Picture mode for PlayerActivity and StandalonePlayerActivity.
 *
 * Scope: Android 8+ (API 26+); every API level enters on leave through [onUserLeaveHint].
 * - Auto-enter PiP on home button press (when video playing)
 * - PiP button in custom controls (hidden where the platform has no PiP)
 * - Remote actions: play/pause
 * - UI adjustments when entering/exiting PiP
 */
class PictureInPictureManager(
    private val activity: android.app.Activity,
    // S0393 U1: binding-agnostic - take the player view + the chrome views to hide in PiP, so both the
    // in-app player (toolbar + command panel) and the standalone hosts (command panel only) can reuse it.
    private var playerView: androidx.media3.ui.PlayerView,
    private var chromeToHide: List<android.view.View>,
    private val getPlayer: () -> ExoPlayer?,
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val isVideoPlaying: () -> Boolean
) {
    private var pipReceiver: BroadcastReceiver? = null
    private var entryWatcher: DefaultLifecycleObserver? = null
    private val savedVisibilitiesById = mutableMapOf<Int, Int>()
    private val savedVisibilitiesByIndex = mutableMapOf<Int, Int>()
    private var hasSavedVisibilities: Boolean = false
    private var hasPipButtonConfig: Boolean = false
    private var lastEnablePip: Boolean = false
    private var lastIsAudio: Boolean = false

    /** Whether PiP is supported on this device (API 26+ and system feature present) */
    val isSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /** Current enabled state - updated by [setupPipButton]. */
    var isEnabled: Boolean = false
        private set

    /**
     * S2026: whether the host is currently in PiP. Read by the hosts' own overlay-visibility
     * updaters, which run on state changes and would otherwise re-show chrome this manager hid.
     * Not derived from `Activity.isInPictureInPictureMode` because that is API 24+ and the legacy
     * flavor ships minSdk 23.
     */
    var isInPipMode: Boolean = false
        private set

    companion object {
        private const val ACTION_PIP_CONTROL = "com.sza.fastmediasorter.PIP_CONTROL"
        private const val EXTRA_CONTROL_TYPE = "control_type"
        private const val CONTROL_PLAY = 1
        private const val CONTROL_PAUSE = 2
        private const val REQUEST_PLAY = 100
        private const val REQUEST_PAUSE = 101
    }

    /**
     * Setup PiP button visibility and click handler.
     * Safe to call repeatedly when settings change.
     * @param isAudio Hide the button for audio-only files (PiP has no visual content for audio).
     */
    fun setupPipButton(enablePip: Boolean, isAudio: Boolean = false) {
        hasPipButtonConfig = true
        lastEnablePip = enablePip
        lastIsAudio = isAudio
        isEnabled = enablePip && isSupported && !isAudio
        val pipButton = playerView.findViewById<ImageButton>(R.id.btnPictureInPicture)
        if (!isEnabled) {
            pipButton?.isVisible = false
            return
        }
        pipButton?.isVisible = true
        pipButton?.setOnClickListener {
            enterPictureInPicture()
        }
    }

    /**
     * Enter PiP mode programmatically.
     * Called from PiP button click or onUserLeaveHint.
     */
    fun enterPictureInPicture() {
        if (!isSupported) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            enterPipApi26()
        }
    }

    /**
     * Try to auto-enter PiP when user leaves activity (home button).
     * Only enters if video is currently playing and PiP is enabled.
     */
    fun onUserLeaveHint(enablePip: Boolean) {
        if (!isSupported || !enablePip) return
        if (!isVideoPlaying()) return
        enterPictureInPicture()
    }

    /**
     * Re-point this manager at a freshly inflated hierarchy after an orientation rebind while
     * preserving the active receiver, entry watcher, button configuration, and pre-PiP snapshot.
     */
    fun rebind(
        newPlayerView: androidx.media3.ui.PlayerView,
        newChromeToHide: List<android.view.View>,
    ) {
        playerView = newPlayerView
        chromeToHide = newChromeToHide
        if (hasPipButtonConfig) {
            setupPipButton(lastEnablePip, lastIsAudio)
        }
        if (isInPipMode) {
            chromeToHide.forEach { view -> view.isVisible = false }
            playerView.useController = false
        }
    }

    /**
     * Handle PiP mode change - update UI visibility.
     */
    fun onPictureInPictureModeChanged(isInPipMode: Boolean) {
        Timber.d("PiPManager: mode changed, isInPip=$isInPipMode")
        val wasInPip = this.isInPipMode
        this.isInPipMode = isInPipMode
        stopWatchingEntry()

        if (isInPipMode) {
            if (!wasInPip && !hasSavedVisibilities) {
                savedVisibilitiesById.clear()
                savedVisibilitiesByIndex.clear()
                chromeToHide.forEachIndexed { index, view ->
                    if (view.id != android.view.View.NO_ID) {
                        savedVisibilitiesById[view.id] = view.visibility
                    } else {
                        savedVisibilitiesByIndex[index] = view.visibility
                    }
                }
                hasSavedVisibilities = true
            }
            chromeToHide.forEach { view -> view.isVisible = false }
            // Hide ExoPlayer controller in PiP (controlled via remote actions)
            playerView.useController = false
            registerPipReceiver()
        } else {
            if (hasSavedVisibilities) {
                chromeToHide.forEachIndexed { index, view ->
                    val saved = if (view.id != android.view.View.NO_ID) {
                        savedVisibilitiesById[view.id]
                    } else {
                        savedVisibilitiesByIndex[index]
                    }
                    saved?.let { view.visibility = it }
                }
                savedVisibilitiesById.clear()
                savedVisibilitiesByIndex.clear()
                hasSavedVisibilities = false
            }
            // Re-enable and explicitly show the controller - useController=true only
            // *permits* showing but does NOT auto-show after being hidden in PiP.
            playerView.useController = true
            playerView.showController()
            unregisterPipReceiver()
        }
    }

    /**
     * Update PiP params when playback state changes (play/pause actions update).
     */
    fun updatePipActions() {
        if (!isSupported) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val params = buildPipParams()
                activity.setPictureInPictureParams(params)
            } catch (e: Exception) {
                Timber.w(e, "PiPManager: failed to update PiP params")
            }
        }
    }

    fun release() {
        stopWatchingEntry()
        unregisterPipReceiver()
    }

    // === Private ===

    // An accepted request can still never become PiP, so no mode callback arrives and only the host
    // returning to the foreground tells.
    private fun watchForAbandonedEntry() {
        stopWatchingEntry()
        val host = activity as? LifecycleOwner ?: return
        var hostPaused = false
        val watcher = object : DefaultLifecycleObserver {
            override fun onPause(owner: LifecycleOwner) {
                hostPaused = true
            }

            // addObserver replays ON_RESUME for a host that is still resumed; only a real return counts.
            override fun onResume(owner: LifecycleOwner) {
                if (!hostPaused) return
                Timber.d("PiPManager: host returned without PiP, restoring controller")
                restoreAfterAbandonedEntry()
            }
        }
        entryWatcher = watcher
        host.lifecycle.addObserver(watcher)
    }

    private fun stopWatchingEntry() {
        entryWatcher?.let { (activity as? LifecycleOwner)?.lifecycle?.removeObserver(it) }
        entryWatcher = null
    }

    // S3776: entry disables the controller before the mode change is confirmed, so every attempt that
    // ends outside PiP has to undo it, or the player is left without controls.
    private fun restoreAfterAbandonedEntry() {
        stopWatchingEntry()
        unregisterPipReceiver()
        playerView.useController = true
        playerView.showController()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun enterPipApi26() {
        try {
            // S2186: hide the controller BEFORE requesting the mode change, not only inside
            // onPictureInPictureModeChanged. That callback fires asynchronously after the system
            // already began the transition, so a controller left visible here gets frozen into
            // the PiP window at whatever instant ExoPlayer's un-clamped currentPosition ticked -
            // observed as a time counter/seek-bar past the clip's duration that never updates
            // again once useController=false stops the controller's refresh loop.
            playerView.useController = false
            watchForAbandonedEntry()
            // Register receiver BEFORE building params so that the PendingIntents
            // inside RemoteActions are guaranteed to have an active receiver.
            registerPipReceiver()
            val params = buildPipParams()
            if (activity.enterPictureInPictureMode(params)) {
                Timber.d("PiPManager: PiP mode requested")
            } else {
                Timber.w("PiPManager: PiP request refused")
                restoreAfterAbandonedEntry()
            }
        } catch (e: Exception) {
            Timber.e(e, "PiPManager: failed to enter PiP")
            restoreAfterAbandonedEntry()
            // S2026: the refusal used to reach the log only, so a tap on the button looked like a dead
            // control. The platform rejects PiP for whole classes of host - a home-type task above all -
            // and the user is owed an answer either way.
            Toast.makeText(activity, R.string.pip_enter_failed, Toast.LENGTH_SHORT).show()
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildPipParams(): PictureInPictureParams {
        val isPlaying = isVideoPlaying()

        val playAction = createRemoteAction(
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
            if (isPlaying) activity.getString(R.string.pip_pause) else activity.getString(R.string.pip_play),
            if (isPlaying) CONTROL_PAUSE else CONTROL_PLAY,
            if (isPlaying) REQUEST_PAUSE else REQUEST_PLAY
        )

        // No auto-enter flag: API 31+ drops a request made while the host is pausing - which is when
        // onUserLeaveHint asks - if the params carry it, and the platform's own auto-enter only reads
        // params published before the pause.
        return PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(listOf(playAction))
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createRemoteAction(
        iconRes: Int,
        title: String,
        controlType: Int,
        requestCode: Int
    ): RemoteAction {
        // setPackage is required on Android 14+ (API 34+): implicit PendingIntent broadcasts
        // are blocked by the system. Without it the BroadcastReceiver never fires.
        val intent = Intent(ACTION_PIP_CONTROL).apply {
            setPackage(activity.packageName)
            putExtra(EXTRA_CONTROL_TYPE, controlType)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            activity,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // The picture-in-picture controls sit on the system's dark scrim whatever our theme is, so the
        // glyph carries the overlay colour itself rather than a theme tint resolved outside our process.
        val icon = Icon.createWithResource(activity, iconRes)
            .setTint(ContextCompat.getColor(activity, R.color.player_overlay_on_primary))
        return RemoteAction(
            icon,
            title,
            title,
            pendingIntent
        )
    }

    private fun registerPipReceiver() {
        if (pipReceiver != null) return
        pipReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val controlType = intent?.getIntExtra(EXTRA_CONTROL_TYPE, 0) ?: return
                when (controlType) {
                    CONTROL_PLAY -> {
                        onPlay()
                        updatePipActions()
                        Timber.d("PiPManager: remote action PLAY")
                    }
                    CONTROL_PAUSE -> {
                        onPause()
                        updatePipActions()
                        Timber.d("PiPManager: remote action PAUSE")
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            activity,
            pipReceiver,
            IntentFilter(ACTION_PIP_CONTROL),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun unregisterPipReceiver() {
        pipReceiver?.let {
            try {
                activity.unregisterReceiver(it)
            } catch (e: Exception) {
                Timber.w(e, "PiPManager: receiver already unregistered")
            }
            pipReceiver = null
        }
    }
}
