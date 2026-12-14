package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.fastmediasorter.data.network.exceptions.NetworkConnectionLostException
import com.sza.fastmediasorter.data.network.exceptions.NetworkErrorClassifier
import com.sza.fastmediasorter.data.network.exceptions.NetworkTimeoutException
import com.sza.fastmediasorter.data.network.exceptions.WifiRequiredException
import com.sza.fastmediasorter.domain.model.HostPort
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The "online, but not reachable from this network" verdict of contract DEVICE-EXCHANGE section 8.3:
 * the producer's Drive records say it is online and inside their TTL, yet none of its endpoints answered from
 * here - typically a carrier NAT on one side. Drive carries no relay, so the honest outcome is to say so
 * instead of reporting an ordinary dropped connection.
 *
 * Held per endpoint for one network epoch: the resolver clears it on a network change and when a
 * candidate of the group answers again.
 */
@Singleton
class SftpRendezvousVerdicts @Inject constructor() {

    // newSetFromMap, not newKeySet(): KeySetView is API 24 and the legacy flavor ships to API 23.
    private val unreachable: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val unreachableViaExchange: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    fun markUnreachableFromHere(endpoints: Collection<HostPort>, viaExchange: Boolean = false) {
        endpoints.forEach {
            val k = key(it.host, it.port)
            unreachable.add(k)
            if (viaExchange) unreachableViaExchange.add(k) else unreachableViaExchange.remove(k)
        }
    }

    fun clear(endpoints: Collection<HostPort>) {
        endpoints.forEach {
            val k = key(it.host, it.port)
            unreachable.remove(k)
            unreachableViaExchange.remove(k)
        }
    }

    fun clearAll() {
        unreachable.clear()
        unreachableViaExchange.clear()
    }

    fun isUnreachableFromHere(host: String, port: Int): Boolean = key(host, port) in unreachable

    /**
     * [failure] wrapped in [SftpPeerUnreachableFromHereException] when the verdict holds for [host]:[port]
     * and the failure is a connectivity one; an authentication or host-key verdict is never masked.
     */
    fun annotate(host: String, port: Int, failure: Throwable): Throwable {
        val k = key(host, port)
        if (k !in unreachable || failure is SftpPeerUnreachableFromHereException) return failure
        val classified = NetworkErrorClassifier.classifySilently(failure)
        val connectivity = classified is NetworkTimeoutException ||
            (classified is NetworkConnectionLostException && classified !is WifiRequiredException)
        return if (connectivity) {
            SftpPeerUnreachableFromHereException(failure, viaExchange = k in unreachableViaExchange)
        } else {
            failure
        }
    }

    fun <T> annotate(host: String, port: Int, result: Result<T>): Result<T> {
        val failure = result.exceptionOrNull() ?: return result
        val annotated = annotate(host, port, failure)
        return if (annotated === failure) result else Result.failure(annotated)
    }

    private fun key(host: String, port: Int): String = "${host.lowercase()}:$port"
}

/**
 * A connect to a producer that is online in Drive or the exchange directory but answered on none of its
 * endpoints from this network. [viaExchange] is true when the producer is already registered on an exchange
 * server and online there, so the user does not receive advice to turn on Access from anywhere.
 */
class SftpPeerUnreachableFromHereException(
    cause: Throwable,
    val viaExchange: Boolean = false,
) : IOException("SFTP peer is online but unreachable from this network", cause)
