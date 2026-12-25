package com.sza.fastmediasorter.domain.network

import com.jcraft.jsch.JSchException
import com.sza.fastmediasorter.R
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException

class ConnectionTestFailureResolverTest {

    @Test
    fun `sftp rejected password reads as refused sign-in`() = assertResolves(
        R.string.addresource_connection_auth_failed,
        JSchException("Auth fail for methods 'password'")
    )

    @Test
    fun `ftp rejected login reads as refused sign-in`() = assertResolves(
        R.string.addresource_connection_auth_failed,
        IOException("FTP authentication failed for user: demo")
    )

    @Test
    fun `smb logon failure reads as refused sign-in`() = assertResolves(
        R.string.addresource_connection_auth_failed,
        IOException("STATUS_LOGON_FAILURE (0xc000006d): Authentication failed")
    )

    @Test
    fun `unknown host wrapped by jsch reads as name not found`() = assertResolves(
        R.string.addresource_connection_host_not_found,
        JSchException("java.net.UnknownHostException: nosuchhost", UnknownHostException("nosuchhost"))
    )

    @Test
    fun `refused port reads as unreachable even when the message looks like an http code`() = assertResolves(
        R.string.addresource_connection_unreachable,
        JSchException("failed to connect (port 40312)", ConnectException("failed to connect (port 40312)"))
    )

    @Test
    fun `refused connection points at the port`() = assertResolves(
        R.string.addresource_connection_refused,
        JSchException("failed to connect", ConnectException("failed to connect: ECONNREFUSED (Connection refused)"))
    )

    @Test
    fun `jsch socket timeout reads as unreachable`() = assertResolves(
        R.string.addresource_connection_unreachable,
        JSchException("timeout: socket is not established")
    )

    @Test
    fun `smb connect timeout reads as unreachable`() = assertResolves(
        R.string.addresource_connection_unreachable,
        IOException("Failed to connect to SMB: Timeout expired", TimeoutException("Timeout expired"))
    )

    @Test
    fun `unrecognised failure keeps the general line`() = assertResolves(
        R.string.addresource_connection_failed,
        IllegalStateException("boom")
    )

    private fun assertResolves(expected: Int, error: Throwable) {
        assertEquals(expected, ConnectionTestFailureResolver.resolve(error))
    }
}
