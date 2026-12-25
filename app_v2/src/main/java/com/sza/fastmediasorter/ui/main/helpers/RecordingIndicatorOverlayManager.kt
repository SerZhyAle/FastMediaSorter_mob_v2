package com.sza.fastmediasorter.ui.main.helpers

import android.view.View
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import timber.log.Timber

/**
 * S0774 rework: shared, non-modal recording indicator - a small pill (dot + timer + pause/resume
 * + stop), reused by [MainScreenRecordingManager] (screen video recording), [MainVoiceCaptureManager]
 * (quick voice capture) and [MainBroadcastManager] (own broadcast) instead of each showing its own
 * full-screen modal `AlertDialog`. Host-neutral: locates its views via [FragmentActivity.findViewById],
 * so it does not depend on `ActivityMainBinding`'s generated type.
 *
 * S5213: every `activity_main` variant mounts it end-aligned in a row of its own at the top of the
 * content area. It must never float over the top bars - its stop button then covers one of their
 * commands - and the content area is already inside the safe bounds, so no inset offset is added here.
 *
 * S1259: all view lookups are nullable and every operation degrades to a no-op when the indicator
 * include is absent from the active layout variant - a missed variant must cost the indicator,
 * never a crash mid-recording (layout-w600dp shipped without the include and NPE'd on show()).
 *
 * Root is looked up by the include-tag id first: `<include android:id=..>` OVERRIDES the included
 * layout's root id, so `recordingIndicatorRoot` does not exist at runtime in any activity_main
 * variant - all three carry the id on the include tag. The root-id fallback covers a future host
 * that mounts `view_recording_indicator` without an id override.
 */
class RecordingIndicatorOverlayManager(private val activity: FragmentActivity) {

    private val root: View? by lazy {
        activity.findViewById(R.id.recordingIndicatorContainer)
            ?: activity.findViewById(R.id.recordingIndicatorRoot)
            ?: null.also { Timber.w("Recording indicator missing from layout variant; degrading to no-op") }
    }
    private val timerView: TextView? by lazy { activity.findViewById(R.id.recordingIndicatorTimer) }
    private val pauseResumeButton: MaterialButton? by lazy {
        activity.findViewById(R.id.recordingIndicatorPauseResume)
    }
    private val stopButton: MaterialButton? by lazy { activity.findViewById(R.id.recordingIndicatorStop) }
    private val cancelButton: MaterialButton? by lazy { activity.findViewById(R.id.recordingIndicatorCancel) }

    /**
     * [onCancel]/[cancelCd] are optional - only voice capture offers a discard-without-saving action;
     * screen recording has no equivalent in its own scope, so the button stays hidden for it.
     */
    fun show(
        accessibleLabel: String,
        stopCd: String,
        onPauseResume: (() -> Unit)? = null,
        onStop: () -> Unit,
        onCancel: (() -> Unit)? = null,
        cancelCd: String? = null,
        onTapRoot: (() -> Unit)? = null,
    ) {
        val rootView = root ?: return
        rootView.contentDescription = accessibleLabel
        // Reset on every show: the hosts share one view, so a previous session's icon would stick.
        setSourceIcon(R.drawable.ic_microphone)
        if (onPauseResume != null) {
            pauseResumeButton?.setOnClickListener { onPauseResume() }
            pauseResumeButton?.isVisible = true
        } else {
            pauseResumeButton?.isVisible = false
        }
        stopButton?.contentDescription = stopCd
        stopButton?.setOnClickListener { onStop() }
        if (onCancel != null) {
            cancelButton?.contentDescription = cancelCd
            cancelButton?.setOnClickListener { onCancel() }
            cancelButton?.isVisible = true
        } else {
            cancelButton?.isVisible = false
        }
        if (onTapRoot != null) {
            rootView.setOnClickListener { onTapRoot() }
        } else {
            rootView.setOnClickListener(null)
        }
        rootView.isVisible = true
    }

    /** Call after [show] by any host whose source is not the microphone. */
    fun setSourceIcon(@DrawableRes iconRes: Int) {
        timerView?.setCompoundDrawablesRelativeWithIntrinsicBounds(iconRes, 0, 0, 0)
    }

    fun updateTimer(text: String) {
        timerView?.text = text
    }

    /** Non-color state distinction (Rule 17/S0774 §3.2): the icon itself swaps, not just a tint. */
    fun setPaused(paused: Boolean, pauseCd: String, resumeCd: String) {
        pauseResumeButton?.setIconResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause)
        pauseResumeButton?.contentDescription = if (paused) resumeCd else pauseCd
    }

    fun dismiss() {
        root?.isVisible = false
    }
}
