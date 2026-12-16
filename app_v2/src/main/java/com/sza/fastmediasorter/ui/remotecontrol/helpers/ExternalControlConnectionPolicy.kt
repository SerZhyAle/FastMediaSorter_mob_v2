package com.sza.fastmediasorter.ui.remotecontrol.helpers

import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.transfer.DrivePollState

/** Google Drive as a carrier of commands. */
internal enum class DriveCarrierState {
    /** This build has no Google Drive, so the window speaks of the exchange server alone. */
    ABSENT,

    /** Turned off, or not signed in. */
    OFF,

    /** Turned on; the first listing has not come back yet. */
    CONNECTING,
    READY,
    UNREACHABLE,
}

/** What section T1 says about this device as a target; [elementId] is null while the line only says that it looks. */
internal enum class ExternalControlConnection(@param:StringRes val labelRes: Int, val elementId: String?) {
    SWITCHED_OFF(R.string.external_control_state_off, ExternalControlElementIds.STATE_OFF),
    LOADING(R.string.remote_control_controllers_loading, null),
    NO_SERVER(R.string.external_control_state_no_server, ExternalControlElementIds.STATE_NO_SERVER),
    NO_CHANNEL(R.string.external_control_state_no_channel, ExternalControlElementIds.STATE_NO_CHANNEL),
    SIGN_IN_AGAIN(R.string.external_control_state_sign_in, ExternalControlElementIds.STATE_SIGN_IN),
    SERVER_OFFLINE(R.string.external_control_state_offline, ExternalControlElementIds.STATE_OFFLINE),
    CHANNEL_OFFLINE(R.string.external_control_state_offline_channel, ExternalControlElementIds.STATE_OFFLINE_CHANNEL),
    READY(R.string.external_control_state_ready, ExternalControlElementIds.STATE_READY),
    ;

    val needsExchange: Boolean
        get() = this == NO_SERVER || this == NO_CHANNEL
}

/**
 * The state line of section T1 (WINDOW.md section 4): one ready carrier is enough, and the words name Google Drive
 * only in a build that has it.
 */
internal object ExternalControlConnectionPolicy {

    fun driveState(supported: Boolean, enabled: Boolean, poll: DrivePollState): DriveCarrierState = when {
        !supported -> DriveCarrierState.ABSENT
        !enabled -> DriveCarrierState.OFF
        else -> when (poll) {
            // The channel is on and this screen is visible, so the poll is about to make its first listing.
            DrivePollState.Off -> DriveCarrierState.CONNECTING
            DrivePollState.SignInRequired, DrivePollState.ConsentRequired -> DriveCarrierState.OFF
            is DrivePollState.Polling, DrivePollState.DailyLimit -> DriveCarrierState.READY
            is DrivePollState.BackingOff -> DriveCarrierState.UNREACHABLE
        }
    }

    fun connection(listening: Boolean, directory: ExternalControlDirectory): ExternalControlConnection {
        val drive = directory.drive
        val serverReady = directory.supported && directory.reachable && directory.signInAgain == null
        val looking = (!directory.checked && !directory.reachable) || drive == DriveCarrierState.CONNECTING
        val withDrive = drive != DriveCarrierState.ABSENT
        return when {
            !listening -> ExternalControlConnection.SWITCHED_OFF
            serverReady || drive == DriveCarrierState.READY -> ExternalControlConnection.READY
            looking -> ExternalControlConnection.LOADING
            directory.signInAgain != null -> ExternalControlConnection.SIGN_IN_AGAIN
            directory.supported || drive == DriveCarrierState.UNREACHABLE ->
                if (withDrive) ExternalControlConnection.CHANNEL_OFFLINE else ExternalControlConnection.SERVER_OFFLINE
            withDrive -> ExternalControlConnection.NO_CHANNEL
            else -> ExternalControlConnection.NO_SERVER
        }
    }
}
