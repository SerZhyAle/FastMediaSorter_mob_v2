package com.sza.fastmediasorter.data.network.exceptions

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException
import com.sza.fastmediasorter.data.remote.sftp.HostKeyMismatchException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class NetworkErrorClassifierTest {

    // ── Already-typed exceptions pass through ────────────────────────────────

    @Test
    fun `classify returns same instance when already NetworkException`() {
        val original = NetworkTimeoutException("already typed")
        val result = NetworkErrorClassifier.classify(original)
        assertTrue(result === original)
    }

    // ── Timeout variants ────────────────────────────────────────────────────

    @Test
    fun `classify SocketTimeoutException as NetworkTimeoutException`() {
        val result = NetworkErrorClassifier.classify(SocketTimeoutException("timeout"))
        assertTrue(result is NetworkTimeoutException)
    }

    @Test
    fun `classify UnknownHostException as NetworkTimeoutException`() {
        val result = NetworkErrorClassifier.classify(UnknownHostException("unknown host"))
        assertTrue(result is NetworkTimeoutException)
    }

    @Test
    fun `classify ConnectException as NetworkTimeoutException`() {
        val result = NetworkErrorClassifier.classify(ConnectException("refused"))
        assertTrue(result is NetworkTimeoutException)
    }

    @Test
    fun `classify NoRouteToHostException as NetworkTimeoutException`() {
        val result = NetworkErrorClassifier.classify(NoRouteToHostException("unreachable"))
        assertTrue(result is NetworkTimeoutException)
    }

    // ── SSL ─────────────────────────────────────────────────────────────────

    @Test
    fun `classify SSLException as NetworkAccessDeniedException`() {
        val result = NetworkErrorClassifier.classify(SSLException("ssl error"))
        assertTrue(result is NetworkAccessDeniedException)
    }

    // ── File not found ───────────────────────────────────────────────────────

    @Test
    fun `classify FileNotFoundException as NetworkFileNotFoundException`() {
        val result = NetworkErrorClassifier.classify(FileNotFoundException("missing"))
        assertTrue(result is NetworkFileNotFoundException)
    }

    @Test
    fun `classify SFTP no-such-file status as NetworkFileNotFoundException`() {
        val missing = SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "No such file")

        listOf(missing, IOException("SFTP read failed", missing)).forEach { error ->
            val result = NetworkErrorClassifier.classifyDetailedSilently(error)
            assertTrue(result.exception is NetworkFileNotFoundException)
            assertFalse(result.usedFallback)
        }
    }

    // ── Message-based: access denied ─────────────────────────────────────────

    @Test
    fun `classify message containing 401 as NetworkAccessDeniedException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("HTTP 401: Unauthorized"))
        assertTrue(result is NetworkAccessDeniedException)
    }

    @Test
    fun `classify message containing 403 as NetworkAccessDeniedException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("HTTP 403: Forbidden"))
        assertTrue(result is NetworkAccessDeniedException)
    }

    @Test
    fun `classify message containing access denied as NetworkAccessDeniedException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("access denied to resource"))
        assertTrue(result is NetworkAccessDeniedException)
    }

    // ── Message-based: not found ─────────────────────────────────────────────

    @Test
    fun `classify message containing 404 as NetworkFileNotFoundException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("HTTP 404: Not Found"))
        assertTrue(result is NetworkFileNotFoundException)
    }

    @Test
    fun `classify message containing STATUS_OBJECT_NAME_NOT_FOUND as NetworkFileNotFoundException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("STATUS_OBJECT_NAME_NOT_FOUND"))
        assertTrue(result is NetworkFileNotFoundException)
    }

    @Test
    fun `classify SMB STATUS_BAD_NETWORK_NAME as NetworkFileNotFoundException`() {
        val result = NetworkErrorClassifier.classify(
            RuntimeException("STATUS_BAD_NETWORK_NAME (0xc00000cc): Could not connect to \\\\192.168.1.110\\medi")
        )
        assertTrue(result is NetworkFileNotFoundException)
    }

    // ── Rate limit ───────────────────────────────────────────────────────────

    @Test
    fun `classify message containing 429 as NetworkRateLimitException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("429 Too Many Requests"))
        assertTrue(result is NetworkRateLimitException)
    }

    @Test
    fun `classify message containing rate limit as NetworkRateLimitException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("rate limit exceeded"))
        assertTrue(result is NetworkRateLimitException)
    }

    @Test
    fun `classify rate limit with Retry-After hint extracts seconds`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("rate limit Retry-After: 30"))
        assertTrue(result is NetworkRateLimitException)
        assertEquals(30L, (result as NetworkRateLimitException).retryAfterSeconds)
    }

    // ── Server errors ────────────────────────────────────────────────────────

    @Test
    fun `classify message containing 500 as NetworkServerErrorException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("server error 500"))
        assertTrue(result is NetworkServerErrorException)
    }

    @Test
    fun `classify message containing 503 as NetworkServerErrorException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("service unavailable 503"))
        assertTrue(result is NetworkServerErrorException)
    }

    @Test
    fun `classify HTTP status 503 embedded in message as NetworkServerErrorException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("Response code: 503"))
        assertTrue(result is NetworkServerErrorException)
        assertEquals(503, (result as NetworkServerErrorException).statusCode)
    }

    // ── Connection lost ──────────────────────────────────────────────────────

    @Test
    fun `classify message connection reset as NetworkConnectionLostException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("connection reset by peer"))
        assertTrue(result is NetworkConnectionLostException)
    }

    // ── Unsupported ──────────────────────────────────────────────────────────

    @Test
    fun `classify message unsupported as NetworkUnsupportedOperationException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("unsupported operation"))
        assertTrue(result is NetworkUnsupportedOperationException)
    }

    // ── Default case ─────────────────────────────────────────────────────────

    @Test
    fun `classify unknown exception as NetworkConnectionLostException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("something weird"))
        assertTrue(result is NetworkConnectionLostException)
    }

    // ── isTransient ──────────────────────────────────────────────────────────

    @Test
    fun `isTransient true for NetworkTimeoutException`() {
        assertTrue(NetworkErrorClassifier.isTransient(NetworkTimeoutException()))
    }

    @Test
    fun `isTransient true for NetworkConnectionLostException`() {
        assertTrue(NetworkErrorClassifier.isTransient(NetworkConnectionLostException()))
    }

    @Test
    fun `isTransient true for NetworkRateLimitException`() {
        assertTrue(NetworkErrorClassifier.isTransient(NetworkRateLimitException()))
    }

    @Test
    fun `isTransient true for NetworkServerErrorException`() {
        assertTrue(NetworkErrorClassifier.isTransient(NetworkServerErrorException()))
    }

    @Test
    fun `isTransient false for NetworkAccessDeniedException`() {
        assertFalse(NetworkErrorClassifier.isTransient(NetworkAccessDeniedException()))
    }

    @Test
    fun `isTransient false for NetworkFileNotFoundException`() {
        assertFalse(NetworkErrorClassifier.isTransient(NetworkFileNotFoundException()))
    }

    @Test
    fun `classify cause is preserved in result`() {
        val cause = RuntimeException("root cause")
        val result = NetworkErrorClassifier.classify(SocketTimeoutException("timeout").also { it.initCause(cause) })
        assertNotNull(result.cause)
    }

    // ── S1055: SSH host-key change / auth reject on the live path ─────────────

    @Test
    fun `classify JSch reject HostKey as NetworkHostKeyChangedException`() {
        val result = NetworkErrorClassifier.classify(JSchException("reject HostKey: 192.168.1.10"))
        assertTrue(result is NetworkHostKeyChangedException)
        assertFalse(NetworkErrorClassifier.isTransient(result))
    }

    @Test
    fun `classify HostKeyMismatchException message as NetworkHostKeyChangedException`() {
        val result = NetworkErrorClassifier.classify(
            HostKeyMismatchException(expected = "SHA256:aaa", actual = "SHA256:bbb")
        )
        assertTrue(result is NetworkHostKeyChangedException)
    }

    // ── S4037: typed fingerprints survive classification ─────────────────────

    @Test
    fun `classified host-key verdict carries both fingerprints from the typed exception`() {
        val result = NetworkErrorClassifier.classify(
            HostKeyMismatchException(expected = "SHA256:aaa", actual = "SHA256:bbb")
        )

        assertTrue(result is NetworkHostKeyChangedException)
        result as NetworkHostKeyChangedException
        assertEquals("SHA256:aaa", result.expectedFingerprint)
        assertEquals("SHA256:bbb", result.actualFingerprint)
    }

    @Test
    fun `message-only JSch verdict keeps the fingerprint fields null`() {
        val result = NetworkErrorClassifier.classify(JSchException("reject HostKey: 192.168.1.10"))

        assertTrue(result is NetworkHostKeyChangedException)
        result as NetworkHostKeyChangedException
        assertEquals(null, result.expectedFingerprint)
        assertEquals(null, result.actualFingerprint)
    }

    @Test
    fun `classify JSch Auth fail as NetworkAccessDeniedException`() {
        val result = NetworkErrorClassifier.classify(JSchException("Auth fail"))
        assertTrue(result is NetworkAccessDeniedException)
        assertFalse(NetworkErrorClassifier.isTransient(result))
    }

    @Test
    fun `classify JSch USERAUTH fail as NetworkAccessDeniedException`() {
        val result = NetworkErrorClassifier.classify(JSchException("USERAUTH fail"))
        assertTrue(result is NetworkAccessDeniedException)
    }

    @Test
    fun `classify wrapped Auth fail cause as NetworkAccessDeniedException`() {
        val wrapped = IOException("Failed to establish SFTP connection: Auth fail", JSchException("Auth fail"))
        val result = NetworkErrorClassifier.classify(wrapped)
        assertTrue(result is NetworkAccessDeniedException)
    }

    @Test
    fun `classify JSch Auth fail as the auth-rejected subtype`() {
        val result = NetworkErrorClassifier.classify(JSchException("Auth fail"))
        assertTrue(result is NetworkAuthRejectedException)
    }

    @Test
    fun `classify wrapped Auth fail cause as the auth-rejected subtype`() {
        val wrapped = IOException("Failed to establish SFTP connection", JSchException("Auth fail"))
        assertTrue(NetworkErrorClassifier.classify(wrapped) is NetworkAuthRejectedException)
    }

    @Test
    fun `plain permission denied status is access denied but not auth rejected`() {
        val result = NetworkErrorClassifier.classify(IOException("permission denied"))
        assertTrue(result is NetworkAccessDeniedException)
        assertFalse(result is NetworkAuthRejectedException)
    }

    @Test
    fun `host key words outside an SSH throwable do not raise a host-key verdict`() {
        val result = NetworkErrorClassifier.classify(IOException("cannot read host key file listing"))
        assertFalse(result is NetworkHostKeyChangedException)
    }

    @Test
    fun `wrapped HostKeyMismatchException is a host-key verdict`() {
        val wrapped = IOException("connect failed", HostKeyMismatchException("SHA256:aaa", "SHA256:bbb"))
        assertTrue(NetworkErrorClassifier.classify(wrapped) is NetworkHostKeyChangedException)
    }

    @Test
    fun `refused connection stays transient with its own message`() {
        val result = NetworkErrorClassifier.classify(ConnectException("refused"))
        assertTrue(NetworkErrorClassifier.isTransient(result))
        assertTrue(result.message.orEmpty().startsWith("Connection refused"))
    }

    @Test
    fun `wrapped refused connection whose message carries a port number stays transient`() {
        val wrapped = JSchException("Session.connect: port 40312 refused", ConnectException("refused"))
        val result = NetworkErrorClassifier.classify(wrapped)
        assertTrue(result is NetworkTimeoutException)
        assertTrue(NetworkErrorClassifier.isTransient(result))
    }

    @Test
    fun `classify SFTP permission denied does not become NetworkHostKeyChangedException`() {
        val result = NetworkErrorClassifier.classify(RuntimeException("permission denied"))
        assertFalse(result is NetworkHostKeyChangedException)
    }

    // SHARE-SESSION 1.3: a server at capacity closes before its banner, and JSch 0.2.26 Session.connect reports
    // that EOF as this exact message; the client must read it as an undetermined transport outcome.
    @Test
    fun `pre-banner close is a transient connection loss, not auth or host key`() {
        val direct = JSchException(JSCH_PRE_BANNER_CLOSE)
        val pooled = IOException("Failed to establish SFTP connection: $JSCH_PRE_BANNER_CLOSE", direct)

        listOf(direct, pooled).forEach { error ->
            val result = NetworkErrorClassifier.classify(error)
            assertTrue(result is NetworkConnectionLostException)
            assertFalse(result is NetworkAccessDeniedException)
            assertFalse(result is NetworkHostKeyChangedException)
            assertTrue(NetworkErrorClassifier.isTransient(result))
        }
    }

    @Test
    fun `isTransient false for NetworkHostKeyChangedException`() {
        assertFalse(NetworkErrorClassifier.isTransient(NetworkHostKeyChangedException()))
    }

    // ── S4037: HostKeyMismatchFinder over wrapped chains ──────────────────────

    @Test
    fun `finder returns null for a null throwable`() {
        assertEquals(null, HostKeyMismatchFinder.find(null))
    }

    @Test
    fun `finder resolves the typed verdict through a wrapped chain`() {
        val wrapped = RuntimeException(
            "ExoPlayer source error",
            IOException("connect failed", HostKeyMismatchException("SHA256:exp", "SHA256:act"))
        )

        assertEquals("SHA256:exp" to "SHA256:act", HostKeyMismatchFinder.find(wrapped))
    }

    @Test
    fun `finder returns null on a chain without a mismatch`() {
        val wrapped = RuntimeException("player failed", SocketTimeoutException("timeout"))

        assertEquals(null, HostKeyMismatchFinder.find(wrapped))
    }

    @Test
    fun `finder falls back to the classified verdict when it carries the pair`() {
        val classified = NetworkHostKeyChangedException(
            expectedFingerprint = "SHA256:exp",
            actualFingerprint = "SHA256:act"
        )

        assertEquals("SHA256:exp" to "SHA256:act", HostKeyMismatchFinder.find(classified))
    }

    @Test
    fun `wrapped NetworkPinRefusedException stays NetworkPinRefusedException ahead of JSch auth rule`() {
        val wrapped = IOException("SFTP error", NetworkPinRefusedException(JSchException("Auth fail")))

        val classified = NetworkErrorClassifier.classify(wrapped)

        assertTrue(classified is NetworkPinRefusedException)
        assertFalse(classified is NetworkAuthRejectedException)
    }

    @Test
    fun `SSH_MSG_DISCONNECT too many authentication failures classifies as auth rejected`() {
        val disconnect = JSchException("SSH_MSG_DISCONNECT: 2 Too many authentication failures")

        val classified = NetworkErrorClassifier.classify(disconnect)

        assertTrue(classified is NetworkAuthRejectedException)
        assertFalse(NetworkErrorClassifier.isTransient(classified))
    }

    @Test
    fun `invalid SFTP path classifies as non-transient NetworkInvalidResourceException`() {
        val detailed = NetworkErrorClassifier.classifyDetailedSilently(Exception("Invalid SFTP path format"))

        assertTrue(detailed.exception is NetworkInvalidResourceException)
        assertFalse(detailed.usedFallback)
        assertFalse(NetworkErrorClassifier.isTransient(detailed.exception))
    }

    private companion object {
        const val JSCH_PRE_BANNER_CLOSE = "connection is closed by foreign host"
    }
}
