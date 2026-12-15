package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateUntrustedException
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class ExchangeLocalFailureClassifierTest {

    @Test
    fun `a dead host or a refused connect is unreachable`() {
        listOf(UnknownHostException("h"), ConnectException("c"), SocketTimeoutException("t"), IOException("x"))
            .forEach { failure ->
                val result = ExchangeLocalFailureClassifier.of(failure)
                assertEquals(failure.javaClass.simpleName, ExchangeMessage.UNREACHABLE_SERVER, result.message)
                assertFalse(result.certificateTimeInvalid)
            }
    }

    @Test
    fun `a null cause is unreachable`() {
        assertEquals(ExchangeMessage.UNREACHABLE_SERVER, ExchangeLocalFailureClassifier.of(null).message)
    }

    @Test
    fun `a broken frame after the handshake is unanswered`() {
        val result = ExchangeLocalFailureClassifier.of(DeviceExchangeWireException("enroll was not answered"))
        assertEquals(ExchangeMessage.UNANSWERED, result.message)
    }

    @Test
    fun `a failed protected handshake is tls-failed`() {
        val result = ExchangeLocalFailureClassifier.of(SSLHandshakeException("handshake failed"))
        assertEquals(ExchangeMessage.TLS_FAILED, result.message)
        assertFalse(result.certificateTimeInvalid)
    }

    @Test
    fun `a dropped or reset tls handshake without alert is unanswered`() {
        val peerClosed = SSLHandshakeException("Connection closed by peer")
        val eofCause = SSLHandshakeException("Remote host terminated the handshake").apply {
            initCause(EOFException("SSL peer shut down incorrectly"))
        }
        val resetCause = SSLException("Read error: Connection reset by peer", SocketException("Connection reset"))
        listOf(peerClosed, eofCause, resetCause).forEach { failure ->
            val result = ExchangeLocalFailureClassifier.of(failure)
            assertEquals(failure.message, ExchangeMessage.UNANSWERED, result.message)
            assertFalse(result.certificateTimeInvalid)
        }
    }

    @Test
    fun `a tls alert or unsupported protocol remains tls-failed`() {
        val fatalAlert = SSLHandshakeException("Received fatal alert: handshake_failure")
        val unsupportedProtocol = SSLHandshakeException("neither TLSv1.3 nor TLSv1.2 is supported")
        listOf(fatalAlert, unsupportedProtocol).forEach { failure ->
            val result = ExchangeLocalFailureClassifier.of(failure)
            assertEquals(failure.message, ExchangeMessage.TLS_FAILED, result.message)
        }
    }

    @Test
    fun `a certificate outside its validity period is tls-failed and points at the clock`() {
        val handshake = SSLHandshakeException("x")
        handshake.initCause(CertificateExpiredException("expired"))
        val expired = IOException("wrapped", handshake)
        val notYet = SSLHandshakeException("y")
        notYet.initCause(CertificateNotYetValidException("early"))
        listOf(expired, notYet).forEach { failure ->
            val result = ExchangeLocalFailureClassifier.of(failure)
            assertEquals(ExchangeMessage.TLS_FAILED, result.message)
            assertTrue(result.certificateTimeInvalid)
        }
    }

    @Test
    fun `a pinned or untrusted certificate is a changed certificate`() {
        val direct = ExchangeLocalFailureClassifier.of(ExchangeCertificateChangedException("a", "b"))
        assertEquals(ExchangeMessage.CERTIFICATE_CHANGED, direct.message)
        assertEquals("a", direct.pinnedFingerprint)
        assertEquals("b", direct.presentedFingerprint)

        val wrapped = ExchangeLocalFailureClassifier.of(
            IOException("wrap", ExchangeCertificateChangedException("p", "q")),
        )
        assertEquals(ExchangeMessage.CERTIFICATE_CHANGED, wrapped.message)
        assertEquals("p", wrapped.pinnedFingerprint)
        assertEquals("q", wrapped.presentedFingerprint)

        val untrusted = ExchangeLocalFailureClassifier.of(ExchangeCertificateUntrustedException("a"))
        assertEquals(ExchangeMessage.CERTIFICATE_CHANGED, untrusted.message)
        assertEquals(null, untrusted.pinnedFingerprint)
        assertEquals("a", untrusted.presentedFingerprint)

        val blankPinned = ExchangeLocalFailureClassifier.of(ExchangeCertificateChangedException(" ", "c"))
        assertEquals(null, blankPinned.pinnedFingerprint)
        assertEquals("c", blankPinned.presentedFingerprint)

        val other = ExchangeLocalFailureClassifier.of(IOException("x"))
        assertEquals(null, other.pinnedFingerprint)
        assertEquals(null, other.presentedFingerprint)
    }

    @Test
    fun `a cyclic cause chain ends`() {
        val first = IOException("a")
        val second = IOException("b", first)
        first.initCause(second)
        assertEquals(ExchangeMessage.UNREACHABLE_SERVER, ExchangeLocalFailureClassifier.of(first).message)
    }
}
