package com.sza.fastmediasorter.domain.streams

/**
 * Recognizes a stream address by its scheme without case: an imported playlist address is stored as the
 * file supplied it (USER-PLAYLIST section 11), so `HTTP://` and `RTSP://` reach the player and the grid.
 */
object StreamAddressSchemes {

    fun isHttp(address: String): Boolean =
        address.startsWith(HTTP_PREFIX, ignoreCase = true) || address.startsWith(HTTPS_PREFIX, ignoreCase = true)

    fun isRtsp(address: String): Boolean = address.startsWith(RTSP_PREFIX, ignoreCase = true)

    fun isStream(address: String): Boolean = isHttp(address) || isRtsp(address)

    private const val HTTP_PREFIX = "http://"
    private const val HTTPS_PREFIX = "https://"
    private const val RTSP_PREFIX = "rtsp://"
}
