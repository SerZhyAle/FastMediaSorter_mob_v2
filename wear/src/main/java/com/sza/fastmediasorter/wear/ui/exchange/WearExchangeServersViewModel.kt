package com.sza.fastmediasorter.wear.ui.exchange

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.wear.data.exchange.WearCircleServerSupport
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeAccountRepository
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeCircleStore
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeControlStreams
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeLiveStream
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeRemoval
import com.sza.fastmediasorter.wear.domain.model.WearExchangeMessage
import com.sza.fastmediasorter.wear.domain.model.WearMarksReport
import com.sza.fastmediasorter.wear.domain.usecase.WearMarksSwitchUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Short connection state shown under an exchange server's login in Settings -> Exchange servers. */
enum class WearExchangeServerState {
    CONNECTED,
    NO_CONNECTION,
    REMOVED_FROM_ACCOUNT,
}

/** Circle access-mode and P22 server-negotiation status shown per entry on the watch. */
enum class WearExchangeCircleUiState {
    PERSONAL,
    STRICT,
    SERVER_NEEDS_UPDATE,
    GUEST_OR_NONE,
}

/** One row in the watch's Exchange servers list: the stored entry paired with its live connection state. */
data class WearExchangeServerRow(
    val entry: WearExchangeEntry,
    val state: WearExchangeServerState,
    val marksFailure: MarksFailure? = null,
    val marksReport: WearMarksReport? = null,
    val circleState: WearExchangeCircleUiState = WearExchangeCircleUiState.STRICT,
)

/** What the screen draws over the list, one at a time; [None] shows the list itself. */
sealed interface WearExchangeServersOverlay {
    data object None : WearExchangeServersOverlay

    /** The actions of one entry: make it outgoing, or remove it. */
    data class Actions(val entry: WearExchangeEntry) : WearExchangeServersOverlay

    data class ConfirmRemoval(val entry: WearExchangeEntry) : WearExchangeServersOverlay

    data object Removing : WearExchangeServersOverlay

    data class Removed(val removal: WearExchangeRemoval) : WearExchangeServersOverlay

    /** The question before the marks of an entry are switched on (STREAM-MARKS-SYNC rule 24). */
    data class AskMarks(val entry: WearExchangeEntry) : WearExchangeServersOverlay

    /** After switching off: whether the watch's list leaves the account too (rule 25). */
    data class AskMarksDelete(val entry: WearExchangeEntry) : WearExchangeServersOverlay

    data class MarksDeleteFailed(val failure: MarksFailure) : WearExchangeServersOverlay
}

/**
 * S4158: the watch's exchange servers - view, choose the outgoing one, remove. Adding exists only on the phone
 * (strategic goal 8), so nothing here creates an entry.
 */
@HiltViewModel
class WearExchangeServersViewModel @Inject constructor(
    private val accounts: WearExchangeAccountRepository,
    streams: WearExchangeControlStreams,
    private val marks: WearMarksSwitchUseCase,
    private val circleStore: WearExchangeCircleStore,
) : ViewModel() {

    /** Null until the store was read once, so the screen never flashes the empty state over a full list. */
    val rows: StateFlow<List<WearExchangeServerRow>?> =
        combine(
            combine(accounts.entries, streams.live, streams.failures) { entries, live, failures ->
                Triple(entries, live, failures)
            },
            marks.failures,
            marks.reports,
            circleStore.stateChanges.onStart { emit("") },
        ) { (entries, live, failures), marksFailures, reports, _ ->
            entries.map { entry ->
                val storedCircle = circleStore.existing(entry.deviceId)
                WearExchangeServerRow(
                    entry = entry,
                    state = resolveServerState(entry.identity, live, failures),
                    marksFailure = marksFailures[entry.identity],
                    marksReport = reports[entry.identity],
                    circleState = resolveCircleUiState(entry, storedCircle),
                )
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    private val mutableOverlay = MutableStateFlow<WearExchangeServersOverlay>(WearExchangeServersOverlay.None)
    val overlay: StateFlow<WearExchangeServersOverlay> = mutableOverlay.asStateFlow()

    fun open(entry: WearExchangeEntry) {
        mutableOverlay.value = WearExchangeServersOverlay.Actions(entry)
    }

    fun makeOutgoing(entry: WearExchangeEntry) {
        mutableOverlay.value = WearExchangeServersOverlay.None
        viewModelScope.launch { accounts.setOutgoing(entry) }
    }

    fun askRemoval(entry: WearExchangeEntry) {
        mutableOverlay.value = WearExchangeServersOverlay.ConfirmRemoval(entry)
    }

    fun remove(entry: WearExchangeEntry) {
        mutableOverlay.value = WearExchangeServersOverlay.Removing
        viewModelScope.launch {
            val removal = accounts.remove(entry)
            mutableOverlay.update { WearExchangeServersOverlay.Removed(removal) }
        }
    }

    fun switchMarks(entry: WearExchangeEntry, isOn: Boolean) {
        if (isOn) {
            mutableOverlay.value = WearExchangeServersOverlay.AskMarks(entry)
        } else {
            mutableOverlay.value = WearExchangeServersOverlay.AskMarksDelete(entry)
            viewModelScope.launch { marks.set(entry.identity, false) }
        }
    }

    fun confirmMarks(entry: WearExchangeEntry) {
        mutableOverlay.value = WearExchangeServersOverlay.None
        viewModelScope.launch { marks.set(entry.identity, true) }
    }

    fun deleteMarks(entry: WearExchangeEntry) {
        mutableOverlay.value = WearExchangeServersOverlay.None
        viewModelScope.launch {
            val failure = marks.delete(entry) ?: return@launch
            mutableOverlay.value = WearExchangeServersOverlay.MarksDeleteFailed(failure)
        }
    }

    fun dismiss() {
        mutableOverlay.value = WearExchangeServersOverlay.None
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

internal fun resolveServerState(
    identity: String,
    live: Map<String, WearExchangeLiveStream>,
    failures: Map<String, WearExchangeMessage>,
): WearExchangeServerState = when {
    identity in live -> WearExchangeServerState.CONNECTED
    failures[identity] == WearExchangeMessage.DEVICE_REVOKED -> WearExchangeServerState.REMOVED_FROM_ACCOUNT
    else -> WearExchangeServerState.NO_CONNECTION
}

internal fun resolveCircleUiState(
    entry: WearExchangeEntry,
    storedCircle: CircleMembershipState?,
): WearExchangeCircleUiState = when {
    entry.circleServerSupport == WearCircleServerSupport.GUEST_NOT_PERMITTED ->
        WearExchangeCircleUiState.GUEST_OR_NONE
    entry.circleServerNeedsUpdate ->
        WearExchangeCircleUiState.SERVER_NEEDS_UPDATE
    storedCircle != null && storedCircle.mode == CircleMode.PERSONAL && storedCircle.identity != null ->
        WearExchangeCircleUiState.PERSONAL
    else ->
        WearExchangeCircleUiState.STRICT
}
