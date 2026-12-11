package com.sza.fastmediasorter.core.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class NetworkStateMonitorOfflineIoTest {

    @Test
    fun `expected offline transport exceptions classify as offline IO`() {
        assertTrue(UnknownHostException("no host").isExpectedOfflineIo())
        assertTrue(ConnectException("ENETUNREACH").isExpectedOfflineIo())
        assertTrue(NoRouteToHostException("no route").isExpectedOfflineIo())
        assertTrue(SocketTimeoutException("timed out").isExpectedOfflineIo())
        assertTrue(SocketException("network unreachable").isExpectedOfflineIo())
    }

    @Test
    fun `wrapped offline transport exception in cause chain classifies as offline IO`() {
        val wrapped = IOException("request failed", ConnectException("ENETUNREACH"))
        assertTrue(wrapped.isExpectedOfflineIo())
    }

    @Test
    fun `SSL exceptions and generic IO exceptions keep full stacktraces`() {
        assertFalse(SSLException("tls error").isExpectedOfflineIo())
        assertFalse(SSLHandshakeException("handshake failed").isExpectedOfflineIo())
        assertFalse(SSLException("tls reset", SocketException("reset")).isExpectedOfflineIo())
        assertFalse(IOException("unexpected protocol error").isExpectedOfflineIo())
        assertFalse((null as Throwable?).isExpectedOfflineIo())
    }
}
