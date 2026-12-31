package com.sza.fastmediasorter.domain.model

/**
 * Live health of one exchange server's background control stream (outgoing tunnel or receive-only stream),
 * independent of whether an SFTP share is published on it.
 */
sealed interface ExchangeStreamHealth {
    data object Connected : ExchangeStreamHealth
    data class Unreachable(val failure: ExchangeLocalFailure? = null) : ExchangeStreamHealth
    data class Refused(val reason: String) : ExchangeStreamHealth
    data object CertificateChanged : ExchangeStreamHealth
    data object SessionReplaced : ExchangeStreamHealth
}
