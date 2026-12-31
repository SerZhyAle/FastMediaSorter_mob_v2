package com.sza.fastmediasorter.data.broadcast.exchange

import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager.BroadcastWire
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeBroadcastPublishState
import com.sza.fastmediasorter.domain.model.ExchangeBroadcastPublishState.LocalOnly
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class ExchangeBroadcastPublishStatesTest {

    @Test
    fun `nothing live is idle whatever the server said`() {
        assertEquals(
            ExchangeBroadcastPublishState.Idle,
            ExchangeBroadcastPublishStates.of(false, listOf(MEMBER), MEMBER, BroadcastWire.Started(ID), true),
        )
    }

    @Test
    fun `no entry at all is local only`() {
        assertEquals(
            LocalOnly(LocalOnly.Reason.NO_ENTRY),
            ExchangeBroadcastPublishStates.of(true, emptyList(), null, BroadcastWire.None, false),
        )
    }

    @Test
    fun `entries none of which may broadcast are local only as guests`() {
        assertEquals(
            LocalOnly(LocalOnly.Reason.GUEST_ONLY),
            ExchangeBroadcastPublishStates.of(true, listOf(GUEST), null, BroadcastWire.None, false),
        )
    }

    @Test
    fun `broadcast-started puts it on the server, relayed when the upload was accepted`() {
        assertEquals(
            ExchangeBroadcastPublishState.OnServer("alice", relayed = true),
            ExchangeBroadcastPublishStates.of(true, listOf(MEMBER), MEMBER, BroadcastWire.Started(ID), true),
        )
    }

    @Test
    fun `a failure carries its table row`() {
        assertEquals(
            ExchangeBroadcastPublishState.Failed("alice", ExchangeMessage.UNREACHABLE_SERVER),
            ExchangeBroadcastPublishStates.of(
                true,
                listOf(MEMBER),
                MEMBER,
                BroadcastWire.Failed(ExchangeMessage.UNREACHABLE_SERVER),
                false,
            ),
        )
    }

    @Test
    fun `sent or not yet sent is still being announced`() {
        val announcing = ExchangeBroadcastPublishState.Announcing("alice")
        assertEquals(
            announcing,
            ExchangeBroadcastPublishStates.of(true, listOf(MEMBER), MEMBER, BroadcastWire.Sent(ID), false),
        )
        assertEquals(
            announcing,
            ExchangeBroadcastPublishStates.of(true, listOf(MEMBER), MEMBER, BroadcastWire.None, false),
        )
    }

    @Test
    fun `server label keeps the login and hides the address of the only producing entry`() {
        assertEquals("alice", ExchangeBroadcastPublishStates.serverLabel(MEMBER, listOf(MEMBER)))
        for (login in listOf("", "exchange.example.org", "exchange.example.org:8443", "192.168.1.20")) {
            val unnamed = MEMBER.copy(login = login)
            assertEquals("", ExchangeBroadcastPublishStates.serverLabel(unnamed, listOf(unnamed, GUEST)))
        }
    }

    @Test
    fun `an unnamed entry shows host and port when two entries may produce`() {
        val unnamed = MEMBER.copy(login = "", host = "192.168.1.20")
        assertEquals(
            "192.168.1.20:8443",
            ExchangeBroadcastPublishStates.serverLabel(unnamed, listOf(unnamed, MEMBER)),
        )
    }

    private companion object {
        const val ID = "OHk_EmsLjquhyn6_Pdw5DQ"
        val MEMBER = DeviceExchangeAccountEntry(
            host = "exchange.example.org",
            port = 8443,
            login = "alice",
            deviceId = "AAAAAAAAAAAAAAAAAAAAAA",
            pinnedCertificate = null,
            outgoing = true,
        )
        val GUEST = MEMBER.copy(accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST)
    }
}
