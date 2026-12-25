package com.sza.fastmediasorter.domain.network

import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.network.exceptions.LocalNetworkPermissionDeniedException
import com.sza.fastmediasorter.data.network.exceptions.NetworkAccessDeniedException
import com.sza.fastmediasorter.data.network.exceptions.NetworkErrorClassifier
import com.sza.fastmediasorter.data.network.exceptions.NetworkErrorMessageMapper
import com.sza.fastmediasorter.data.network.exceptions.NetworkPeerUnreachableException
import com.sza.fastmediasorter.data.network.exceptions.NetworkTimeoutException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException

/** Picks the line the connection-test dialog shows for a failed SMB, SFTP or FTP test. */
internal object ConnectionTestFailureResolver {

    private const val MAX_CAUSE_DEPTH = 8

    @StringRes
    fun resolve(error: Throwable): Int {
        val verdict = NetworkErrorClassifier.classifySilently(error)
        val causes = generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
        return when {
            verdict is LocalNetworkPermissionDeniedException || verdict is NetworkPeerUnreachableException ->
                NetworkErrorMessageMapper.toMessageRes(verdict)
            causes.any { it is UnknownHostException } -> R.string.addresource_connection_host_not_found
            causes.any { it.isRefusedConnection() } -> R.string.addresource_connection_refused
            // Exception types outrank the classifier verdict: its text heuristics read a port such as
            // 40312 inside a ConnectException message as HTTP 403.
            causes.any { it.isSocketFailure() } -> R.string.addresource_connection_unreachable
            verdict is NetworkAccessDeniedException -> R.string.addresource_connection_auth_failed
            verdict is NetworkTimeoutException -> R.string.addresource_connection_unreachable
            else -> R.string.addresource_connection_failed
        }
    }

    private fun Throwable.isRefusedConnection(): Boolean {
        val text = message.orEmpty()
        return this is ConnectException &&
            (text.contains("ECONNREFUSED") || text.contains("Connection refused", ignoreCase = true))
    }

    private fun Throwable.isSocketFailure(): Boolean =
        this is ConnectException ||
            this is NoRouteToHostException ||
            this is SocketTimeoutException ||
            this is TimeoutException
}
