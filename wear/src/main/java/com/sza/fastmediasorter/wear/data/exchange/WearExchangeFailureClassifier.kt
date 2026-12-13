package com.sza.fastmediasorter.wear.data.exchange

import com.sza.fastmediasorter.wear.domain.model.WearExchangeMessage
import java.io.EOFException
import java.net.SocketException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException

/**
 * Reads the row of contract DEVICE-EXCHANGE 25 item CZ and 1.34 item HQ off what a connect or an open threw: a
 * refusal reason, a certificate the pin does not accept, a frame or TLS handshake the server dropped without an
 * alert (`unanswered`), a protected connection that could not be set up, and everything else as "cannot reach".
 */
object WearExchangeFailureClassifier {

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

    fun of(failure: Throwable?): WearExchangeMessage {
        val chain = generateSequence(failure) { it.cause }.take(MAX_CHAIN).toList()
        val refused = chain.filterIsInstance<WearExchangeRefusedException>().firstOrNull()
        return when {
            refused != null -> WearExchangeMessage.fromWire(refused.reason)
            chain.any { it is WearExchangeNotEnrolledException } -> WearExchangeMessage.DEVICE_REVOKED
            chain.any {
                it is WearExchangeCertificateChangedException || it is WearExchangeCertificateUntrustedException
            } -> WearExchangeMessage.CERTIFICATE_CHANGED
            chain.any { it is WearExchangeWireException } || isDroppedHandshakeWithoutAlert(chain) ->
                WearExchangeMessage.UNANSWERED
            chain.any { it is SSLException } -> WearExchangeMessage.TLS_FAILED
            else -> WearExchangeMessage.UNREACHABLE_SERVER
        }
    }

    /**
     * DEVICE-EXCHANGE 1.34 item HQ: an accepted connection closed or reset before the TLS handshake ended with no
     * alert reads as `unanswered`; TLS alerts, local refusals, and certificate rejections remain `tls-failed`.
     */
    fun isDroppedHandshakeWithoutAlert(failure: Throwable?): Boolean =
        isDroppedHandshakeWithoutAlert(generateSequence(failure) { it.cause }.take(MAX_CHAIN).toList())

    private fun isDroppedHandshakeWithoutAlert(chain: List<Throwable>): Boolean {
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
