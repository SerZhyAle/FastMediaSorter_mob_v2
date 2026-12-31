package com.sza.fastmediasorter.ui.sos

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.viewModels
import com.google.android.material.button.MaterialButtonToggleGroup
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivitySosBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.sos.SosMode
import com.sza.fastmediasorter.ui.common.help.HelpOverlayEntryManager
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintIds
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintManager
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * S3216: the phone's distress signal - the window that starts it, reshapes it and stops it.
 *
 * The signal itself lives in [SosService] and not here, so it survives this window being destroyed
 * (strategic §6, Resolved). What the activity owns is the second lamp: the root background flashes on the
 * same Morse beat as the torch, which is what makes a phone with no flash unit still a light.
 *
 * Reachable three ways - the programs surfaces, the Tourist dashboard, and an incoming start from the
 * paired watch - and the third is why [EXTRA_MODE] exists: a signal started on the watch must come up
 * here in the same mode rather than in whatever this phone last used.
 *
 * S5141: the first two open the window idle - nothing sounds or flashes until Start is pressed - while a
 * watch start, and a return from the running signal's notification, show the signal already running.
 */
@AndroidEntryPoint
class SosActivity : BaseActivity<ActivitySosBinding>() {

    private val viewModel: SosViewModel by viewModels()
    private val hintManager by lazy { OneTimeHintManager(this) }
    private var helpEntry: HelpOverlayEntryManager? = null

    @Inject
    lateinit var startFromWatchNotifier: SosStartFromWatchNotifier

    override fun getViewBinding(): ActivitySosBinding = ActivitySosBinding.inflate(layoutInflater)

    /**
     * The window is half the signal, so it may not go dark while the signal runs. The flag lives on this
     * window, so [BaseActivity] drops it with the window and the hold cannot outlive the program.
     */
    override fun keepScreenAwakeFor(settings: AppSettings): Boolean = true

    /**
     * Asked for here rather than in the manifest: both attributes exist only from API 27 and the
     * `legacy` flavor builds against 23, so a manifest declaration would be a lint failure on it. A
     * start arriving from the watch has to reach the screen of a phone lying locked in a pack.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        startFromWatchNotifier.dismiss()
    }

    /**
     * Held as a field so [onDestroy] can hand the same instance back: `addOnButtonCheckedListener` has a
     * matching `remove`, and a group that outlives this window - it does not, but the symmetry is what
     * the listener gate reads - would keep calling into a dead view model.
     */
    private val modeCheckedListener =
        MaterialButtonToggleGroup.OnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val mode = modeOf(checkedId)
                // The service is re-started rather than asked to change: both halves of the signal are
                // idempotent, so one entry point both starts and reshapes it.
                if (viewModel.select(mode)) SosService.start(this, mode)
            }
        }

    /** The stop button finishes the window, so onDestroy must not send a second stop behind it. */
    private var stopRequested = false

    override fun setupViews() {
        helpEntry = HelpOverlayEntryManager(this, binding.sosRoot, javaClass.simpleName, null)
        binding.btnSosStartStop.setOnClickListener { onStartStopPressed() }
        binding.groupSosMode.addOnButtonCheckedListener(modeCheckedListener)
        hintManager.bind(
            hintId = OneTimeHintIds.SOS_OVERVIEW,
            container = binding.layoutSosHint,
            closeButton = binding.btnDismissSosHint,
            focusFallback = { binding.btnSosStartStop },
        )
        viewModel.refreshTorchAvailability(this)
        val requested = intent?.getStringExtra(EXTRA_MODE)?.let(SosMode::fromNameOrDefault)
        // S5141 ADR-2: a mode in the intent is a start already made on the watch, so it needs no press here.
        if (viewModel.resolveInitialMode(requested) && requested != null) {
            SosService.start(this, requested)
        }
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.mode) { mode -> mode?.let(::applyMode) }
        collectOnLifecycle(viewModel.running) { renderState() }
        collectOnLifecycle(viewModel.soundAvailable) { renderState() }
        collectOnLifecycle(viewModel.torchAvailable) { renderState() }
        collectOnLifecycle(viewModel.isLit) { renderState() }
    }

    /**
     * Leaving by the system back gesture must end the signal too - a hidden siren is not a paused one.
     * S5141: only a signal that runs is stopped, so leaving an idle screen sends the watch nothing.
     */
    override fun onDestroy() {
        helpEntry?.release()
        helpEntry = null
        binding.groupSosMode.removeOnButtonCheckedListener(modeCheckedListener)
        binding.btnSosStartStop.setOnClickListener(null)
        applyWindowBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        if (isFinishing && !stopRequested && viewModel.running.value != null) {
            viewModel.requestStopEverywhere()
            SosService.stop(this)
        }
        super.onDestroy()
    }

    /** Reflects the chosen mode in the chip group; starting anything is the Start button's job (ADR-1). */
    private fun applyMode(mode: SosMode) {
        val target = buttonIdOf(mode)
        if (binding.groupSosMode.checkedButtonId != target) {
            binding.groupSosMode.check(target)
        }
        renderState()
    }

    private fun onStartStopPressed() {
        if (viewModel.running.value != null) {
            stopAndLeave()
        } else {
            viewModel.confirmStart()?.let { mode -> SosService.start(this, mode) }
        }
    }

    /**
     * One render for every input, because each of them - the running mode, the chosen mode, the two
     * availabilities and the strobe phase - changes what more than one view shows.
     */
    private fun renderState() {
        val running = viewModel.running.value
        val chosen = viewModel.mode.value
        val soundAvailable = viewModel.soundAvailable.value
        val lightRunning = running?.engagesLight == true
        // A mode without light leaves the window at its resting colour rather than at whatever phase
        // the previous mode was in when it was switched.
        renderStrobe(lightRunning && viewModel.isLit.value)
        applyWindowBrightness(
            if (lightRunning) MAX_BRIGHTNESS else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        )
        binding.btnSosStartStop.setText(if (running != null) R.string.sos_stop_action else R.string.sos_start_action)
        binding.btnSosStartStop.isEnabled = running != null || (chosen != null && viewModel.canStart(chosen))
        binding.btnSosModeSoundOnly.isEnabled = soundAvailable || running == SosMode.SOUND_ONLY
        renderOutputStatus(soundAvailable, viewModel.torchAvailable.value)
    }

    /** Contract SOS-SIGNAL rule 5: each unavailable output named on its own line, with its reason. */
    private fun renderOutputStatus(soundAvailable: Boolean, torchAvailable: Boolean) {
        val lines = buildList {
            if (!torchAvailable) add(getString(R.string.sos_torch_unavailable))
            if (!soundAvailable) add(getString(R.string.sos_sound_unavailable))
        }
        binding.tvSosOutputStatus.text = lines.joinToString(separator = "\n")
        binding.tvSosOutputStatus.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * S3333: the strobe is only as bright as the window it flashes in, and a phone that dimmed itself
     * before the signal started flashes at that dimmed level - which is what a daylight rescuer does not
     * see. Only this window's attribute is touched, never the device's own brightness setting, so leaving
     * the window is the whole of the restore.
     */
    private fun applyWindowBrightness(value: Float) {
        // renderState runs on every strobe span; rewriting the window attributes that often relayouts the
        // window for nothing.
        if (appliedBrightness == value) return
        appliedBrightness = value
        window.attributes = window.attributes.apply { screenBrightness = value }
    }

    private var appliedBrightness: Float? = null

    private fun renderStrobe(lit: Boolean) {
        binding.viewSosFlash.visibility = if (lit) View.VISIBLE else View.GONE
    }

    private fun stopAndLeave() {
        stopRequested = true
        viewModel.requestStopEverywhere()
        SosService.stop(this)
        finish()
    }

    private fun modeOf(buttonId: Int): SosMode = when (buttonId) {
        R.id.btnSosModeSoundOnly -> SosMode.SOUND_ONLY
        R.id.btnSosModeLightOnly -> SosMode.LIGHT_ONLY
        else -> SosMode.ALL
    }

    private fun buttonIdOf(mode: SosMode): Int = when (mode) {
        SosMode.ALL -> R.id.btnSosModeAll
        SosMode.SOUND_ONLY -> R.id.btnSosModeSoundOnly
        SosMode.LIGHT_ONLY -> R.id.btnSosModeLightOnly
    }

    companion object {

        private const val MAX_BRIGHTNESS = 1.0f

        const val EXTRA_MODE = "sos_mode"

        fun createIntent(context: Context): Intent = Intent(context, SosActivity::class.java)

        /** The window opened in a named mode, which is how a start from the paired watch arrives. */
        fun createIntent(context: Context, mode: SosMode): Intent =
            createIntent(context).putExtra(EXTRA_MODE, mode.name)
    }
}
