package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateUntrustedException
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import java.io.EOFException
import java.net.SocketException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException

/**
 * Tells the local failures of contract DEVICE-EXCHANGE 25 item CZ and 1.34 item HQ apart from the exception a
 * connect threw: a pinned or untrusted certificate, a server that did not answer after TCP accept or after the
 * handshake (including a peer close/reset before the TLS handshake ended without an alert), a protected connection
 * that could not be set up, and everything else as "cannot reach".
 */
object ExchangeLocalFailureClassifier {

    private const val MAX_CHAIN = 8
    private val PEER_DROP_MESSAGES = listOf(
        "connection closed by peer",
        "connection reset",
        "reset by peer",
        "remote host terminated the handshake",
        "remote host closed connection during handshake",
        "ssl peer shut down incorrectly",
        "broken pipe",
        "unexpected eof",
    )

    fun of(failure: Throwable?): ExchangeLocalFailure {
        val chain = generateSequence(failure) { it.cause }.take(MAX_CHAIN).toList()
        val timeInvalid = chain.any { it is CertificateExpiredException || it is CertificateNotYetValidException }
        val certChanged = chain.filterIsInstance<ExchangeCertificateChangedException>().firstOrNull()
        val certUntrusted = chain.filterIsInstance<ExchangeCertificateUntrustedException>().firstOrNull()
        val message = when {
            certChanged != null || certUntrusted != null -> ExchangeMessage.CERTIFICATE_CHANGED
            chain.any { it is DeviceExchangeWireException } || isDroppedHandshakeWithoutAlert(chain) ->
                ExchangeMessage.UNANSWERED
            timeInvalid || chain.any { it is SSLException } -> ExchangeMessage.TLS_FAILED
            else -> ExchangeMessage.UNREACHABLE_SERVER
        }
        val pinnedFingerprint = certChanged?.pinned?.takeIf { it.isNotBlank() }
        val presentedFingerprint = (certChanged?.presented ?: certUntrusted?.presented)?.takeIf { it.isNotBlank() }
        return ExchangeLocalFailure(message, timeInvalid, pinnedFingerprint, presentedFingerprint)
    }

    /**
     * DEVICE-EXCHANGE 1.34 item HQ: an accepted connection closed or reset before the TLS handshake ended with no
     * alert reads as `unanswered`; TLS alerts, local refusals, and certificate rejections remain `tls-failed`.
     */
    fun isDroppedHandshakeWithoutAlert(chain: List<Throwable>): Boolean {
        val hasSsl = chain.any { it is SSLException }
        val noCertOrAlert = chain.none { it is CertificateException } &&
            chain.none { it.message?.contains("alert", ignoreCase = true) == true }
        val peerDropped = chain.any { it is EOFException || it is SocketException } ||
            chain.any { throwable -> throwable is SSLException && isPeerDropMessage(throwable.message) }
        return hasSsl && noCertOrAlert && peerDropped
    }

    private fun isPeerDropMessage(message: String?): Boolean {
        val lower = message?.lowercase() ?: return false
        return PEER_DROP_MESSAGES.any { it in lower }
    }
}
