package com.sza.fastmediasorter.domain.ocr

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Closed set of reasons a language pack is not usable (`OCR-OVERLAY` 1.5 F112 rule 7): each one maps to its own
 * message and action, so a user offline is never told the model is broken.
 */
enum class OcrPackFailure {
    OFFLINE,
    SOURCE_UNREACHABLE,
    INTERRUPTED,
    NO_SPACE,
    CORRUPT,
    UNSUPPORTED_LANGUAGE,
    ENGINE_MISSING,
    PACK_MISSING;

    companion object {
        fun classify(error: Throwable): OcrPackFailure = when (error) {
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> OFFLINE
            is SocketTimeoutException -> INTERRUPTED
            is SecurityException -> NO_SPACE
            is IOException -> if (error.message.orEmpty().contains("ENOSPC")) NO_SPACE else INTERRUPTED
            else -> INTERRUPTED
        }
    }
}

/** Outcome of one pack download: installed and verified, or the reason it is not. */
sealed class OcrPackDownloadResult {
    object Installed : OcrPackDownloadResult()
    data class Failed(val failure: OcrPackFailure) : OcrPackDownloadResult()
}
