package com.sza.fastmediasorter.domain.model

/**
 * How a connection to the exchange server failed before any answer: the table row it reads as, whether the
 * server's certificate was outside its validity period, which points at this device's clock (item CY step
 * `device-clock`), and for `CERTIFICATE_CHANGED` the expected pinned and newly presented SHA-256 fingerprints.
 */
data class ExchangeLocalFailure(
    val message: ExchangeMessage,
    val certificateTimeInvalid: Boolean = false,
    val pinnedFingerprint: String? = null,
    val presentedFingerprint: String? = null,
)
