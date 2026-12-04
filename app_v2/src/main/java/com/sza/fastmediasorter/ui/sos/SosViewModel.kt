package com.sza.fastmediasorter.ui.sos

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.domain.model.sos.SosMode
import com.sza.fastmediasorter.domain.usecase.sos.GetSosModeUseCase
import com.sza.fastmediasorter.domain.usecase.sos.SaveSosModeUseCase
import com.sza.fastmediasorter.domain.usecase.wear.SendSosCommandToWatchUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * S3216: holds the mode the phone's distress signal runs in, and the strobe phase the screen flashes on.
 *
 * The mode is persisted rather than kept for the window's lifetime: the next emergency starts in the mode
 * the last one ended in, which is the only default the owner can have expressed without being asked a
 * question while something is wrong.
 *
 * S5141: the screen has two states, read from the signal itself rather than kept here - idle, where a
 * mode is only chosen, and signalling, where a mode change reshapes the running signal. Only an explicit
 * Start, or a start already made on the watch, begins it (contract SOS-SIGNAL rule 4).
 *
 * The activity reads the strobe phase and the output availability from here rather than from the
 * managers directly, so the host never reaches past the layer above it for state.
 */
@HiltViewModel
class SosViewModel @Inject constructor(
    private val getSosMode: GetSosModeUseCase,
    private val saveSosMode: SaveSosModeUseCase,
    private val sendSosCommandToWatch: SendSosCommandToWatchUseCase,
    @ApplicationScope private val applicationScope: CoroutineScope,
    private val torchManager: SosTorchManager,
    soundGenerator: SosSoundGenerator,
) : ViewModel() {

    private val selectedMode = MutableStateFlow<SosMode?>(null)

    /** The chosen mode, or null until the stored one has been read. */
    val mode: StateFlow<SosMode?> = selectedMode.asStateFlow()

    /** The mode the signal is running in, or null while the screen is idle. */
    val running: StateFlow<SosMode?> = SosService.active

    /** Whether the signal is in an engaged span right now, so the window can flash with it. */
    val isLit: StateFlow<Boolean> = torchManager.isLit

    /** False after the siren failed to open; the screen names it and withholds the sound-only mode. */
    val soundAvailable: StateFlow<Boolean> = soundGenerator.available

    /** False without a usable rear torch; the screen strobe still carries the light. */
    val torchAvailable: StateFlow<Boolean> = torchManager.torchAvailable

    /**
     * Settles the mode the screen opens with and answers whether the signal must start right now.
     *
     * - A signal already running (the notification, a rotation, a start the watch handler raised) is
     *   shown as it is.
     * - A mode the watch named is a gesture already made there (ADR-2): adopted, persisted, and started
     *   at once - but NOT echoed back, because the watch is already signalling in it and answering its
     *   own command would start a loop between the two devices (§06.4).
     * - Otherwise the stored mode is preselected and nothing starts (ADR-1).
     */
    fun resolveInitialMode(requested: SosMode?): Boolean {
        if (selectedMode.value != null) return false
        val active = SosService.active.value
        val startNow = active == null && requested != null
        when {
            active != null -> selectedMode.value = active
            requested != null -> {
                selectedMode.value = requested
                viewModelScope.launch { saveSosMode(requested) }
            }
            else -> viewModelScope.launch { selectedMode.value = getSosMode() }
        }
        return startNow
    }

    /**
     * Records [mode] as the chosen one and persists it. Answers whether a running signal must be
     * reshaped - only then is the paired watch told, since an idle choice starts nothing anywhere.
     */
    fun select(mode: SosMode): Boolean {
        if (selectedMode.value == mode) return false
        selectedMode.value = mode
        val reshape = SosService.active.value != null
        viewModelScope.launch {
            saveSosMode(mode)
            if (reshape) sendSosCommandToWatch.start(mode)
        }
        return reshape
    }

    /** Whether [mode] has any output left on this phone; the screen strobe is always one for light modes. */
    fun canStart(mode: SosMode): Boolean = mode.engagesLight || soundAvailable.value

    /**
     * The explicit Start: answers the mode to start in and asks the paired watch for the same, or null
     * when nothing is chosen yet or the chosen mode has no output.
     */
    fun confirmStart(): SosMode? {
        val chosen = selectedMode.value?.takeIf(::canStart) ?: return null
        applicationScope.launch { sendSosCommandToWatch.start(chosen) }
        return chosen
    }

    /** Reads the flash presence while idle, so the screen can name a missing torch before any start. */
    fun refreshTorchAvailability(context: Context) {
        torchManager.refreshTorchAvailability(context.applicationContext)
    }

    /**
     * Asks the paired watch to stop as well (§3.3: switching off either device ends the signal on both).
     *
     * On the application scope rather than [viewModelScope]: the window is closing as this is called,
     * and a command cancelled with the scope would leave the watch sounding alone.
     */
    fun requestStopEverywhere() {
        applicationScope.launch { sendSosCommandToWatch.stop() }
    }
}
