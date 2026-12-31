package com.sza.fastmediasorter.wear.ui.phonecamera

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.data.wear.CameraSessionCommandSender
import com.sza.fastmediasorter.wear.domain.model.CameraLensDto
import com.sza.fastmediasorter.wear.domain.model.PhoneCameraFailure
import com.sza.fastmediasorter.wear.domain.model.PhoneCameraSessionState
import com.sza.fastmediasorter.wear.domain.model.StreamChannelReason
import com.sza.fastmediasorter.wear.domain.model.StreamChannelVerdict
import com.sza.fastmediasorter.wear.domain.model.WearStreamPlaybackTarget
import com.sza.fastmediasorter.wear.domain.repository.PhoneCameraSessionHolder
import com.sza.fastmediasorter.wear.domain.usecase.EvaluateStreamStartUseCase
import com.sza.fastmediasorter.wear.domain.usecase.PrepareEphemeralStreamPlaybackUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * What the phone-camera screen draws.
 *
 * [playbackTarget] is separate from the state rather than a case of it: the screen navigates once on
 * it, and folding it into the state would re-fire the navigation on every recomposition that
 * re-read the same Live value.
 */
data class PhoneCameraUiState(
    val session: PhoneCameraSessionState = PhoneCameraSessionState.Idle,
    val playbackTarget: WearStreamPlaybackTarget? = null,
)

/**
 * S2551: the watch's side of a phone camera session - ask, watch, switch lens, stop.
 *
 * The link is judged BEFORE anything is sent. Strategic criterion 4 forbids the endless load, and a
 * watch on Bluetooth that asked first would open a camera on the phone that nothing here could ever
 * reach - the phone would serve, the owner would be shown a spinner, and the only visible symptom
 * would be a warm phone.
 */
@HiltViewModel
class PhoneCameraViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val holder: PhoneCameraSessionHolder,
    private val sender: CameraSessionCommandSender,
    private val evaluateStreamStart: EvaluateStreamStartUseCase,
    private val prepareEphemeralPlayback: PrepareEphemeralStreamPlaybackUseCase,
) : ViewModel() {

    private val _state = MutableStateFlow(PhoneCameraUiState())
    val state: StateFlow<PhoneCameraUiState> = _state.asStateFlow()

    /**
     * The target the player was already opened for. The screen stays on the back stack under the
     * player, so Back recomposes it from scratch; without this memory the same Live target would
     * send the owner straight back into the player and the Stop chip would never be reachable.
     */
    private var consumedTargetId: Long? = null

    init {
        viewModelScope.launch {
            holder.state.collect { session -> _state.value = uiStateFor(session) }
        }
    }

    fun start() {
        val verdict = evaluateStreamStart.forPhoneCamera()
        if (verdict is StreamChannelVerdict.Refuse) {
            // Refused locally, so nothing is sent: the phone must not open a camera for a watch that
            // has already established it cannot reach the address the phone would answer with.
            holder.markRefused(verdict.reason.asSessionFailure())
            return
        }
        sender.start()
    }

    fun switchLens(lensId: String) {
        sender.switchLens(lensId)
    }

    fun stop() {
        sender.stop()
    }

    /** Called once the player was opened for the current target; the same session never reopens it. */
    fun consumePlaybackTarget() {
        consumedTargetId = _state.value.playbackTarget?.fileId ?: return
        _state.update { it.copy(playbackTarget = null) }
    }

    /** Leaving the screen ends the session, which is strategic criterion 3 read literally. */
    override fun onCleared() {
        if (holder.state.value is PhoneCameraSessionState.Live) {
            sender.stop()
        }
        super.onCleared()
    }

    private fun uiStateFor(session: PhoneCameraSessionState): PhoneCameraUiState {
        val target = (session as? PhoneCameraSessionState.Live)?.let(::prepareTargetFor)
        // A session that is no longer Live forgets the consumed id, so the next session opens the
        // player again even when the phone answers with the same address.
        if (target == null) {
            consumedTargetId = null
        }
        return PhoneCameraUiState(
            session = session,
            playbackTarget = target?.takeIf { it.fileId != consumedTargetId }
        )
    }

    private fun prepareTargetFor(live: PhoneCameraSessionState.Live): WearStreamPlaybackTarget =
        prepareEphemeralPlayback(url = live.url, title = titleOf(live.lenses, live.activeLensId))

    /**
     * The live lens names the session, so the player's title changes with the lens rather than
     * reading "phone camera" through every switch. The wire carries a key, never a word: the title is
     * shown to the wearer, so it is resolved in the watch's own locale here.
     */
    private fun titleOf(lenses: List<CameraLensDto>, activeLensId: String?): String {
        val titleRes = when (lenses.firstOrNull { it.id == activeLensId }?.labelKey) {
            LENS_KEY_BACK -> R.string.wear_phone_camera_lens_back
            LENS_KEY_FRONT -> R.string.wear_phone_camera_lens_front
            else -> R.string.wear_phone_camera_live
        }
        return context.getString(titleRes)
    }
}

/**
 * The link verdict as this screen states it.
 *
 * `NOT_ON_WIFI` stays distinct from the narrow-link reason all the way to the words: strategic
 * criterion 4 requires the owner to be told to turn Wi-Fi on, not that the channel is too slow.
 */
private fun StreamChannelReason.asSessionFailure(): PhoneCameraFailure = when (this) {
    StreamChannelReason.NOT_ON_WIFI -> PhoneCameraFailure.NOT_ON_WIFI
    StreamChannelReason.NO_LINK -> PhoneCameraFailure.NO_NETWORK
    StreamChannelReason.NARROW_LINK -> PhoneCameraFailure.NARROW_LINK
    StreamChannelReason.BANDWIDTH_UNKNOWN, StreamChannelReason.UNVALIDATED_LINK ->
        PhoneCameraFailure.UNKNOWN
}
