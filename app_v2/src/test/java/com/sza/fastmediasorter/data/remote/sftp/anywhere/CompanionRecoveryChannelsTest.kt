package com.sza.fastmediasorter.data.remote.sftp.anywhere

import android.content.Context
import com.sza.fastmediasorter.core.network.NetworkContextAnalyzer
import com.sza.fastmediasorter.domain.model.CompanionRecoveryChannel
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies Google Drive recovery channel gating for companion SFTP shares. */
class CompanionRecoveryChannelsTest {

    private val context = mockk<Context>(relaxed = true)
    private val rendezvous = mockk<SftpRendezvousDirectory>()
    private val networkContextAnalyzer = mockk<NetworkContextAnalyzer>()
    private val channels = CompanionRecoveryChannels(context, rendezvous, networkContextAnalyzer)

    @Test
    fun `home wifi with lan pc share suppresses google drive advice`() {
        every { rendezvous.needsDriveSignIn } returns true
        every { networkContextAnalyzer.hasWifi() } returns true
        every { networkContextAnalyzer.extractHost(LAN_PATH) } returns LAN_HOST
        every { networkContextAnalyzer.isLocalNetworkHost(LAN_HOST) } returns true

        val result = channels.deadChannels(companionResource(path = LAN_PATH))

        assertTrue(result.isEmpty())
    }

    @Test
    fun `home wifi with lan primary and wan fallback still suppresses google drive advice`() {
        every { rendezvous.needsDriveSignIn } returns true
        every { networkContextAnalyzer.hasWifi() } returns true
        every { networkContextAnalyzer.extractHost(LAN_PATH) } returns LAN_HOST
        every { networkContextAnalyzer.isLocalNetworkHost(LAN_HOST) } returns true
        every { networkContextAnalyzer.isLocalNetworkHost(WAN_HOST) } returns false

        val resource = companionResource(
            path = LAN_PATH,
            altAccessPaths = listOf(HostPort(WAN_HOST, SFTP_PORT)),
        )

        assertTrue(channels.deadChannels(resource).isEmpty())
    }

    @Test
    fun `off wifi includes google drive advice when drive sign-in is needed`() {
        every { rendezvous.needsDriveSignIn } returns true
        every { networkContextAnalyzer.hasWifi() } returns false

        val result = channels.deadChannels(companionResource(path = LAN_PATH))

        assertEquals(listOf(CompanionRecoveryChannel.GOOGLE_DRIVE), result)
    }

    @Test
    fun `drive attached resource on wifi includes google drive advice when sign-in is needed`() {
        every { rendezvous.needsDriveSignIn } returns true
        every { networkContextAnalyzer.hasWifi() } returns true

        val resource = companionResource(path = LAN_PATH, exchangeAccount = "drive")

        assertEquals(listOf(CompanionRecoveryChannel.GOOGLE_DRIVE), channels.deadChannels(resource))
    }

    @Test
    fun `wan only resource on wifi includes google drive advice when sign-in is needed`() {
        every { rendezvous.needsDriveSignIn } returns true
        every { networkContextAnalyzer.hasWifi() } returns true
        every { networkContextAnalyzer.extractHost(WAN_PATH) } returns WAN_HOST
        every { networkContextAnalyzer.isLocalNetworkHost(WAN_HOST) } returns false

        val result = channels.deadChannels(companionResource(path = WAN_PATH))

        assertEquals(listOf(CompanionRecoveryChannel.GOOGLE_DRIVE), result)
    }

    @Test
    fun `signed in drive never reports google drive as dead`() {
        every { rendezvous.needsDriveSignIn } returns false
        every { networkContextAnalyzer.hasWifi() } returns false

        assertTrue(channels.deadChannels(companionResource(path = LAN_PATH)).isEmpty())
    }

    @Test
    fun `unpinned sftp resource reports no dead recovery channels`() {
        every { rendezvous.needsDriveSignIn } returns true
        every { networkContextAnalyzer.hasWifi() } returns false

        val unpinned = companionResource(path = LAN_PATH, hostKeyFingerprint = null)

        assertTrue(channels.deadChannels(unpinned).isEmpty())
    }

    private fun companionResource(
        path: String,
        hostKeyFingerprint: String? = PIN,
        altAccessPaths: List<HostPort> = emptyList(),
        exchangeAccount: String? = null,
    ) = MediaResource(
        id = RESOURCE_ID,
        name = "PC Share",
        path = path,
        type = ResourceType.SFTP,
        hostKeyFingerprint = hostKeyFingerprint,
        altAccessPaths = altAccessPaths,
        accessNote = "LAN",
        exchangeAccount = exchangeAccount,
    )

    private companion object {
        const val RESOURCE_ID = 42L
        const val SFTP_PORT = 2222
        const val PIN = "SHA256:abc123"
        const val LAN_HOST = "192.168.1.20"
        const val WAN_HOST = "203.0.113.10"
        const val LAN_PATH = "sftp://$LAN_HOST:$SFTP_PORT/photos"
        const val WAN_PATH = "sftp://$WAN_HOST:$SFTP_PORT/photos"
    }
}
