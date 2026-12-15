package com.sza.fastmediasorter.wear.ui.apps.ticket

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.data.wear.WearTicketSubmitClient
import com.sza.fastmediasorter.wear.data.wear.WearTicketSubmitOutcome
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import javax.inject.Inject

private const val TICKER_INTERVAL_MS = 500L
private const val MAX_RECORDING_MS = 5L * 60L * 1000L

/** FMSAND-5642: UI state for the debug watch ticket composer. */
data class WearTicketUiState(
    val recording: Boolean = false,
    val elapsedMillis: Long = 0L,
    val recordedDurationMillis: Long? = null,
    val hasRecording: Boolean = false,
    val sending: Boolean = false,
    @StringRes val outcomeRes: Int? = null,
    val outcomeArg: String? = null,
    @StringRes val errorRes: Int? = null
)

/**
 * FMSAND-5642: coordinates voice recording and Data Layer submission of a watch debug ticket.
 * Failed sends retain the temporary recording so the user can retry without re-recording.
 */
@HiltViewModel
class WearTicketViewModel @Inject constructor(
    private val voiceRecorder: WearTicketVoiceRecorder,
    private val submitClient: WearTicketSubmitClient,
) : ViewModel() {

    private val mutableState = MutableStateFlow(WearTicketUiState())
    val uiState: StateFlow<WearTicketUiState> = mutableState.asStateFlow()

    private var recordedFile: File? = null
    private var recordingStartedAtMs: Long = 0L
    private var tickerJob: Job? = null

    fun startRecording() {
        val current = mutableState.value
        if (current.recording || current.sending) return

        discardRecordedFile()
        mutableState.update {
            it.copy(
                recording = true,
                elapsedMillis = 0L,
                recordedDurationMillis = null,
                hasRecording = false,
                outcomeRes = null,
                outcomeArg = null,
                errorRes = null
            )
        }
        viewModelScope.launch {
            val started = voiceRecorder.start()
            if (!started) {
                mutableState.update {
                    it.copy(recording = false, errorRes = R.string.wear_ticket_voice_failed)
                }
                return@launch
            }
            recordingStartedAtMs = System.currentTimeMillis()
            startTicker()
        }
    }

    fun stopRecording() {
        if (!mutableState.value.recording) return
        tickerJob?.cancel()
        tickerJob = null
        val durationMs = (System.currentTimeMillis() - recordingStartedAtMs).coerceAtLeast(0L)
        viewModelScope.launch {
            val file = voiceRecorder.stop()
            if (file == null) {
                mutableState.update {
                    it.copy(
                        recording = false,
                        elapsedMillis = 0L,
                        hasRecording = false,
                        recordedDurationMillis = null,
                        errorRes = R.string.wear_ticket_voice_failed
                    )
                }
            } else {
                recordedFile = file
                mutableState.update {
                    it.copy(
                        recording = false,
                        elapsedMillis = durationMs,
                        recordedDurationMillis = durationMs,
                        hasRecording = true,
                        errorRes = null
                    )
                }
            }
        }
    }

    fun sendTicket() {
        val current = mutableState.value
        val file = recordedFile
        val durationMs = current.recordedDurationMillis ?: 0L
        if (current.sending || current.recording) return
        if (file == null || !file.isFile) {
            mutableState.update { it.copy(errorRes = R.string.wear_ticket_voice_failed, hasRecording = false) }
            return
        }

        mutableState.update {
            it.copy(sending = true, outcomeRes = null, outcomeArg = null, errorRes = null)
        }
        viewModelScope.launch {
            val outcome = submitClient.submit(file, durationMs)
            Timber.i("Watch ticket submit outcome: %s", outcome::class.java.simpleName)
            applyOutcome(outcome)
        }
    }

    private fun applyOutcome(outcome: WearTicketSubmitOutcome) {
        when (outcome) {
            is WearTicketSubmitOutcome.Delivered -> {
                discardRecordedFile()
                mutableState.update {
                    it.copy(
                        sending = false,
                        hasRecording = false,
                        recordedDurationMillis = null,
                        elapsedMillis = 0L,
                        outcomeRes = R.string.wear_ticket_sent,
                        outcomeArg = null,
                        errorRes = null
                    )
                }
            }
            WearTicketSubmitOutcome.NoConnectedPhone -> setFailureOutcome(R.string.wear_ticket_no_phone)
            WearTicketSubmitOutcome.PhoneDidNotAnswer -> setFailureOutcome(R.string.wear_ticket_no_answer)
            is WearTicketSubmitOutcome.PhoneRefused ->
                setFailureOutcome(R.string.wear_ticket_refused, outcome.reason)
            WearTicketSubmitOutcome.VoiceMissing -> setFailureOutcome(R.string.wear_ticket_voice_failed)
            WearTicketSubmitOutcome.TooLarge -> setFailureOutcome(R.string.wear_ticket_too_large)
            WearTicketSubmitOutcome.Failed -> setFailureOutcome(R.string.wear_ticket_send_failed)
        }
    }

    private fun setFailureOutcome(@StringRes resId: Int, arg: String? = null) {
        mutableState.update {
            it.copy(sending = false, outcomeRes = resId, outcomeArg = arg)
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = viewModelScope.launch {
            while (isActive) {
                delay(TICKER_INTERVAL_MS)
                val elapsed = (System.currentTimeMillis() - recordingStartedAtMs).coerceAtLeast(0L)
                mutableState.update { it.copy(elapsedMillis = elapsed) }
                if (elapsed >= MAX_RECORDING_MS) {
                    stopRecording()
                    break
                }
            }
        }
    }

    private fun discardRecordedFile() {
        val old = recordedFile
        recordedFile = null
        voiceRecorder.discardFile(old)
    }

    override fun onCleared() {
        tickerJob?.cancel()
        discardRecordedFile()
        voiceRecorder.release()
        super.onCleared()
    }
}
