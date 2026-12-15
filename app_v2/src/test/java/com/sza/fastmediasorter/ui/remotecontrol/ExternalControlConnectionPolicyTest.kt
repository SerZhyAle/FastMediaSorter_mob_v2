package com.sza.fastmediasorter.ui.remotecontrol

import com.sza.fastmediasorter.domain.transfer.DrivePollState
import com.sza.fastmediasorter.ui.remotecontrol.helpers.DriveCarrierState
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlConnection
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlConnectionPolicy
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** REMOTE-CONTROL WINDOW.md section 4 T1: the first state that holds, for a product with two carriers. */
class ExternalControlConnectionPolicyTest {

    private val noServer = ExternalControlDirectory(checked = true)
    private val serverUp = ExternalControlDirectory(checked = true, supported = true, reachable = true)
    private val serverDown = ExternalControlDirectory(checked = true, supported = true, reachable = false)
    private val serverSignIn = serverUp.copy(signInAgain = "connection")

    @Test
    fun `a switched off window says so whatever the carriers do`() {
        assertEquals(
            ExternalControlConnection.SWITCHED_OFF,
            ExternalControlConnectionPolicy.connection(false, serverUp.copy(drive = DriveCarrierState.READY)),
        )
    }

    @Test
    fun `one ready carrier of either kind is ready`() {
        assertEquals(ExternalControlConnection.READY, state(serverUp, DriveCarrierState.OFF))
        assertEquals(ExternalControlConnection.READY, state(noServer, DriveCarrierState.READY))
        assertEquals(ExternalControlConnection.READY, state(serverDown, DriveCarrierState.READY))
        assertEquals(ExternalControlConnection.READY, state(serverSignIn, DriveCarrierState.READY))
    }

    @Test
    fun `nothing connected names both carriers only in a build that has Google Drive`() {
        assertEquals(ExternalControlConnection.NO_CHANNEL, state(noServer, DriveCarrierState.OFF))
        assertEquals(ExternalControlConnection.NO_SERVER, state(noServer, DriveCarrierState.ABSENT))
        assertTrue(ExternalControlConnection.NO_CHANNEL.needsExchange)
        assertTrue(ExternalControlConnection.NO_SERVER.needsExchange)
        assertFalse(ExternalControlConnection.CHANNEL_OFFLINE.needsExchange)
    }

    @Test
    fun `an account that must sign in again comes before an unreachable carrier`() {
        assertEquals(ExternalControlConnection.SIGN_IN_AGAIN, state(serverSignIn, DriveCarrierState.OFF))
        assertEquals(ExternalControlConnection.SIGN_IN_AGAIN, state(serverSignIn, DriveCarrierState.UNREACHABLE))
    }

    @Test
    fun `no reachable carrier is offline`() {
        assertEquals(ExternalControlConnection.CHANNEL_OFFLINE, state(serverDown, DriveCarrierState.OFF))
        assertEquals(ExternalControlConnection.CHANNEL_OFFLINE, state(noServer, DriveCarrierState.UNREACHABLE))
        assertEquals(ExternalControlConnection.SERVER_OFFLINE, state(serverDown, DriveCarrierState.ABSENT))
    }

    @Test
    fun `the line looks for a carrier until the first answer`() {
        assertEquals(ExternalControlConnection.LOADING, state(ExternalControlDirectory(), DriveCarrierState.OFF))
        assertEquals(ExternalControlConnection.LOADING, state(noServer, DriveCarrierState.CONNECTING))
    }

    @Test
    fun `the Drive poll becomes a carrier state`() {
        val polling = DrivePollState.Polling(intervalMs = 60_000L)

        assertEquals(DriveCarrierState.ABSENT, drive(supported = false, enabled = true, poll = polling))
        assertEquals(DriveCarrierState.OFF, drive(supported = true, enabled = false, poll = polling))
        assertEquals(DriveCarrierState.CONNECTING, drive(supported = true, enabled = true, poll = DrivePollState.Off))
        assertEquals(DriveCarrierState.READY, drive(supported = true, enabled = true, poll = polling))
        assertEquals(DriveCarrierState.READY, drive(supported = true, enabled = true, poll = DrivePollState.DailyLimit))
        assertEquals(
            DriveCarrierState.OFF,
            drive(supported = true, enabled = true, poll = DrivePollState.SignInRequired),
        )
        assertEquals(
            DriveCarrierState.UNREACHABLE,
            drive(supported = true, enabled = true, poll = DrivePollState.BackingOff(untilMs = 1L)),
        )
    }

    private fun state(directory: ExternalControlDirectory, drive: DriveCarrierState) =
        ExternalControlConnectionPolicy.connection(listening = true, directory = directory.copy(drive = drive))

    private fun drive(supported: Boolean, enabled: Boolean, poll: DrivePollState) =
        ExternalControlConnectionPolicy.driveState(supported, enabled, poll)
}
