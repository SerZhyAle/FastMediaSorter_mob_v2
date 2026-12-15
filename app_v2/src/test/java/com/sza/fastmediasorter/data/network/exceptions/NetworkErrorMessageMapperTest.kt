package com.sza.fastmediasorter.data.network.exceptions

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.NetworkContextAnalyzer
import com.sza.fastmediasorter.domain.model.ResourceType
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * S0118 - narrow tests for [NetworkErrorMessageMapper.toMessageRes].
 *
 * Resource-only behavior: no Android Context needed, so these tests run as plain
 * JVM unit tests and serve as regression coverage for the friendly-copy contract
 * around network errors.
 */
class NetworkErrorMessageMapperTest {

    @Test
    fun `timeout exception maps to error_network_timeout`() {
        val res = NetworkErrorMessageMapper.toMessageRes(SocketTimeoutException("timed out"))
        assertEquals(R.string.error_network_timeout, res)
    }

    @Test
    fun `unknown host maps to timeout`() {
        // NetworkErrorClassifier treats an unresolved host as a transient timeout condition,
        // so DNS failures surface the timeout copy rather than connection-lost.
        val res = NetworkErrorMessageMapper.toMessageRes(UnknownHostException("no host"))
        assertEquals(R.string.error_network_timeout, res)
    }

    @Test
    fun `SFTP auth rejection asks to re-pair`() {
        assertEquals(REPAIR, contextAware(NetworkAuthRejectedException("Auth fail"), ResourceType.SFTP))
    }

    @Test
    fun `a refused resource PIN maps to its own message and not to re-pairing`() {
        val refused = NetworkPinRefusedException()

        assertEquals(R.string.error_network_pin_refused, NetworkErrorMessageMapper.toMessageRes(refused))
        assertEquals(R.string.error_network_pin_refused, NetworkErrorMessageMapper.toMessageRes(refused as Throwable))
    }

    @Test
    fun `SFTP permission denied status keeps the access-denied message`() {
        assertEquals(ACCESS_DENIED, contextAware(NetworkAccessDeniedException("permission denied"), ResourceType.SFTP))
    }

    @Test
    fun `FTP access denied keeps the re-pair guidance`() {
        assertEquals(REPAIR, contextAware(NetworkAccessDeniedException("530 login"), ResourceType.FTP))
    }

    @Test
    fun `plain SFTP connection loss keeps the generic message and does not name the companion app`() {
        val exception = NetworkConnectionLostException("gone")
        assertEquals(CONNECTION_LOST, contextAware(exception, ResourceType.SFTP, networkUp = true))
    }

    @Test
    fun `companion SFTP connection loss names the companion app`() {
        val exception = NetworkConnectionLostException("gone")
        val companion = contextAware(exception, ResourceType.SFTP, companionOrigin = true, networkUp = true)
        assertEquals(COMPANION_UNREACHABLE, companion)
    }

    @Test
    fun `non-PC shared device SFTP connection loss uses device-neutral copy`() {
        val exception = NetworkConnectionLostException("gone")
        val message = contextAware(
            exception = exception,
            type = ResourceType.SFTP,
            sharedOrigin = NetworkErrorMessageMapper.SharedOrigin.SHARED_DEVICE,
            networkUp = true,
        )
        assertEquals(SHARED_DEVICE_UNREACHABLE, message)
    }

    @Test
    fun `invalid resource record maps to invalid-record message rather than companion unreachable`() {
        val exception = NetworkInvalidResourceException("Invalid SFTP path format")
        val message = contextAware(
            exception = exception,
            type = ResourceType.SFTP,
            sharedOrigin = NetworkErrorMessageMapper.SharedOrigin.SHARED_DEVICE,
            networkUp = true,
        )
        assertEquals(INVALID_RECORD, message)
    }

    @Test
    fun `offline phone reports device offline instead of bare connection lost`() {
        val exception = NetworkConnectionLostException("gone")
        val offline = contextAware(exception, ResourceType.SFTP, companionOrigin = true, networkUp = false)
        assertEquals(PHONE_OFFLINE, offline)
    }

    private fun contextAware(
        exception: NetworkException,
        type: ResourceType,
        companionOrigin: Boolean = false,
        networkUp: Boolean = false,
    ): String = contextAware(
        exception = exception,
        type = type,
        sharedOrigin = if (companionOrigin) {
            NetworkErrorMessageMapper.SharedOrigin.PC_COMPANION
        } else {
            NetworkErrorMessageMapper.SharedOrigin.NONE
        },
        networkUp = networkUp,
    )

    private fun contextAware(
        exception: NetworkException,
        type: ResourceType,
        sharedOrigin: NetworkErrorMessageMapper.SharedOrigin,
        networkUp: Boolean = false,
    ): String {
        val context = mockk<Context> {
            every { getString(R.string.error_companion_repair_needed) } returns REPAIR
            every { getString(R.string.error_network_access_denied) } returns ACCESS_DENIED
            every { getString(R.string.error_companion_unreachable) } returns COMPANION_UNREACHABLE
            every { getString(R.string.error_shared_device_unreachable) } returns SHARED_DEVICE_UNREACHABLE
            every { getString(R.string.error_resource_invalid_record) } returns INVALID_RECORD
            every { getString(R.string.error_network_connection_lost) } returns CONNECTION_LOST
            every { getString(R.string.error_network_phone_offline) } returns PHONE_OFFLINE
        }
        val analyzer = mockk<NetworkContextAnalyzer>(relaxed = true) {
            every { hasAnyNetwork() } returns networkUp
        }
        return NetworkErrorMessageMapper.toContextAwareMessage(
            context = context,
            exception = exception,
            resourceType = type,
            resourcePath = "sftp://h:22/",
            contextAnalyzer = analyzer,
            sharedOrigin = sharedOrigin,
        )
    }

    @Test
    fun `generic IOException maps to a non-zero resource id`() {
        // Friendly-copy regression: even unclassified IO errors must still resolve to
        // a real string resource so the user never sees an empty placeholder.
        val res = NetworkErrorMessageMapper.toMessageRes(IOException("boom"))
        assert(res != 0) { "Resource id must be non-zero" }
    }

    private companion object {
        const val REPAIR = "repair"
        const val ACCESS_DENIED = "access-denied"
        const val COMPANION_UNREACHABLE = "companion-unreachable"
        const val SHARED_DEVICE_UNREACHABLE = "shared-device-unreachable"
        const val INVALID_RECORD = "invalid-record"
        const val CONNECTION_LOST = "connection-lost"
        const val PHONE_OFFLINE = "phone-offline"
    }
}
