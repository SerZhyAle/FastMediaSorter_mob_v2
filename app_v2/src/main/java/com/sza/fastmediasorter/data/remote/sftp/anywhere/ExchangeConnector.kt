package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.fastmediasorter.core.network.isExpectedOfflineIo
import com.sza.fastmediasorter.core.security.PrivateDiagnosticValues
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeCertificateFingerprint
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeWireException
import timber.log.Timber
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Opens one stream to an exchange server - the control stream or one tunnel's data stream. */
interface ExchangeConnector {

    /**
     * Throws [ExchangeCertificateUntrustedException] or [ExchangeCertificateChangedException] when [trust]
     * refuses the certificate the server presented, and [IOException] when it cannot be reached.
     */
    fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection

    /**
     * As [connect], handing [adopt] the socket before any blocking stage, so a cancelled owner can close a TCP
     * connect or a TLS handshake still in progress. A connector with no socket of its own adopts the finished
     * connection instead.
     */
    fun connect(host: String, port: Int, trust: ExchangeTrust, adopt: (Closeable) -> Unit): ExchangeConnection =
        connect(host, port, trust).also(adopt)
}

/** How the server's certificate is judged (contract DEVICE-EXCHANGE 7.1 with amendment D). */
sealed interface ExchangeTrust {

    /**
     * The platform trust store first; only when it refuses the chain does the leaf have to equal [pinned],
     * the fingerprint the user accepted or a descriptor stated (7.7). A pin that differs is refused unless
     * [pinnedKey], the public-key fingerprint an entry keeps beside its leaf (19 item AY), equals the presented
     * leaf's key: that is a renewal of the same server. A descriptor's pin carries no key and never renews.
     */
    data class Verified(val pinned: String?, val pinnedKey: String? = null) : ExchangeTrust
}

/**
 * A connected stream with the fingerprints of the certificate the server presented on it: the leaf DER and its
 * public key ([keyFingerprint], null only where a test stands in for the TLS connector).
 */
class ExchangeConnection(
    val socket: Socket,
    val certificateFingerprint: String,
    val keyFingerprint: String? = null,
    /** The platform validated the chain (1.12 item EW): a pin held for this server governed nothing here. */
    val platformValidated: Boolean = false,
) : Closeable {
    val input: InputStream get() = socket.getInputStream()
    val output: OutputStream get() = socket.getOutputStream()

    override fun close() = socket.close()
}

/** The platform does not trust the server and nothing is pinned: the user must accept [presented] first. */
class ExchangeCertificateUntrustedException(val presented: String) :
    IOException("exchange server certificate is not trusted by the platform and not accepted")

/** The server presented [presented] where [pinned] was accepted; both are shown, never replaced silently. */
class ExchangeCertificateChangedException(val pinned: String, val presented: String) :
    IOException("exchange server certificate differs from the pinned one")

/** The decision of amendment D, apart from the socket so it can be judged without a TLS server. */
object ExchangeTrustDecision {

    /**
     * [RENEWED] is accepted like [ACCEPT]; the caller that keeps the pin replaces its leaf with the presented one.
     * [PLATFORM] is accepted too, with a pin held and left as it is: not used, not replaced, not dropped.
     */
    enum class Verdict { ACCEPT, RENEWED, PLATFORM, UNTRUSTED, CHANGED }

    /**
     * The platform check comes first, every time (1.12 item EW): a chain it validates is trusted whatever pin is
     * held. Only a leaf the platform refuses meets the pin, whose validity dates never refuse it (19 item AY), and
     * another leaf passes only on a known key: a pin whose key was never learned cannot tell a renewal from a
     * substitute.
     */
    fun decide(
        trust: ExchangeTrust,
        platformTrusted: Boolean,
        presented: String,
        presentedKey: String? = null,
    ): Verdict = when (trust) {
        is ExchangeTrust.Verified -> when {
            platformTrusted -> if (trust.pinned == null) Verdict.ACCEPT else Verdict.PLATFORM
            trust.pinned == null -> Verdict.UNTRUSTED
            trust.pinned == presented -> Verdict.ACCEPT
            trust.pinnedKey != null && trust.pinnedKey == presentedKey -> Verdict.RENEWED
            else -> Verdict.CHANGED
        }
    }
}

/**
 * TLS to the exchange server with the trust model of contract DEVICE-EXCHANGE amendment D: a CA-signed
 * deployment is trusted through the platform store and pinned nowhere, because its leaf renews on the CA's
 * schedule and a device holding no password could never re-enroll past a stale pin; a self-signed leaf is
 * trusted only by the fingerprint the user accepted.
 *
 * The handshake itself never fails on trust: the decision runs after it and before a single envelope is
 * written, so a refused server receives nothing but the handshake.
 */
@Singleton
class TlsExchangeConnector internal constructor(private val handshakeTimeoutMs: Int) : ExchangeConnector {

    @Inject
    constructor() : this(HANDSHAKE_TIMEOUT_MS)

    override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection =
        connect(host, port, trust) { }

    override fun connect(
        host: String,
        port: Int,
        trust: ExchangeTrust,
        adopt: (Closeable) -> Unit,
    ): ExchangeConnection {
        val inspector = InspectingTrustManager(platformTrustManager())
        val context = SSLContext.getInstance(TLS).apply { init(null, arrayOf(inspector), null) }
        val socket = context.socketFactory.createSocket() as SSLSocket
        adopt(socket)
        openSocket(socket, host, port)
        val presented = inspector.presented
        if (presented == null) {
            Timber.w("Exchange connect: handshake finished with no certificate (%s:%d)", host, port)
            socket.close()
            throw IOException("exchange server presented no certificate")
        }
        val platformTrusted = inspector.chainTrusted &&
            HttpsURLConnection.getDefaultHostnameVerifier().verify(host, socket.session)
        val presentedKey = inspector.presentedKey
        val verdict = ExchangeTrustDecision.decide(trust, platformTrusted, presented, presentedKey)
        Timber.d(
            "Exchange connect: TLS %s %s, presented=%s key=%s pinned=%s chainTrusted=%s platformTrusted=%s verdict=%s",
            socket.session.protocol,
            socket.session.cipherSuite,
            presented,
            presentedKey,
            (trust as? ExchangeTrust.Verified)?.pinned,
            inspector.chainTrusted,
            platformTrusted,
            verdict,
        )
        val accepted = verdict == ExchangeTrustDecision.Verdict.ACCEPT ||
            verdict == ExchangeTrustDecision.Verdict.RENEWED ||
            verdict == ExchangeTrustDecision.Verdict.PLATFORM
        if (!accepted) socket.close()
        return when (verdict) {
            ExchangeTrustDecision.Verdict.ACCEPT,
            ExchangeTrustDecision.Verdict.RENEWED -> ExchangeConnection(socket, presented, presentedKey)
            ExchangeTrustDecision.Verdict.PLATFORM ->
                ExchangeConnection(socket, presented, presentedKey, platformValidated = true)
            ExchangeTrustDecision.Verdict.UNTRUSTED -> throw ExchangeCertificateUntrustedException(presented)
            ExchangeTrustDecision.Verdict.CHANGED -> throw ExchangeCertificateChangedException(
                pinned = (trust as? ExchangeTrust.Verified)?.pinned.orEmpty(),
                presented = presented,
            )
        }
    }

    private fun openSocket(socket: SSLSocket, host: String, port: Int) {
        val address = InetSocketAddress(host, port)
        // DIAGNOSTIC-REPORT section 10: a connect failure names the address in its message, by name and by IP.
        PrivateDiagnosticValues.register(host, address.address?.hostAddress)
        Timber.d("Exchange connect: %s:%d resolved=%s", host, port, address.address?.hostAddress)
        try {
            ExchangeTlsProtocols.restrict(socket)
            socket.connect(address, CONNECT_TIMEOUT_MS)
        } catch (e: IOException) {
            logConnectFailure(host, port, e)
            socket.close()
            throw e
        }
        Timber.d("Exchange connect: TCP established to %s:%d, starting TLS handshake", host, port)
        // A peer that accepts TCP and never speaks TLS would otherwise hold the socket and its IO worker forever.
        try {
            socket.soTimeout = handshakeTimeoutMs
            socket.startHandshake()
            socket.soTimeout = 0
        } catch (e: SSLException) {
            closeWithConnectLog(socket, host, port, e)
        } catch (e: EOFException) {
            rethrowHandshakeDrop(socket, host, port, e)
        } catch (e: SocketException) {
            rethrowHandshakeDrop(socket, host, port, e)
        } catch (e: IOException) {
            closeWithConnectLog(socket, host, port, e)
        }
    }

    private fun closeWithConnectLog(socket: SSLSocket, host: String, port: Int, e: IOException): Nothing {
        logConnectFailure(host, port, e)
        socket.close()
        throw e
    }

    private fun rethrowHandshakeDrop(socket: SSLSocket, host: String, port: Int, e: IOException): Nothing {
        logConnectFailure(host, port, e)
        val wasOpen = !socket.isClosed
        socket.close()
        throw if (wasOpen) DeviceExchangeWireException("connection closed before TLS handshake ended", e) else e
    }

    private fun logConnectFailure(host: String, port: Int, e: IOException) {
        // The class and message are what tells a refused port, a timeout and a failed handshake apart.
        if (e.isExpectedOfflineIo()) {
            Timber.w(
                "Exchange connect failed before any envelope (%s:%d, %s: %s)",
                host,
                port,
                e.javaClass.simpleName,
                e.message,
            )
        } else {
            Timber.w(
                e,
                "Exchange connect failed before any envelope (%s:%d, %s)",
                host,
                port,
                e.javaClass.simpleName,
            )
        }
    }

    private fun platformTrustManager(): X509TrustManager? {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
    }

    // Records what the platform thinks of the chain instead of failing the handshake on it.
    private class InspectingTrustManager(private val platform: X509TrustManager?) : X509TrustManager {
        @Volatile
        var presented: String? = null

        @Volatile
        var presentedKey: String? = null

        @Volatile
        var chainTrusted: Boolean = false

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("the exchange connector never accepts client connections")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("server presented no certificate")
            presented = certificateFingerprint(leaf.encoded)
            presentedKey = certificateFingerprint(leaf.publicKey.encoded)
            // A self-signed or private-CA leaf fails here; the pin decides after the handshake.
            val platformCheck = platform ?: return
            chainTrusted = runCatching { platformCheck.checkServerTrusted(chain, authType) }.isSuccess
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        private const val TLS = "TLS"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val HANDSHAKE_TIMEOUT_MS = 15_000

        /**
         * `SHA256:` plus the unpadded base64 digest of [der] - the leaf DER, or its public key's encoding for the
         * key half of a pin (19 item AY) - in the family's host-key text form. Encoded
         * without `java.util.Base64` so a descriptor's pin is checkable on the API 23 `legacy` build (S4160).
         */
        fun certificateFingerprint(der: ByteArray): String = ExchangeCertificateFingerprint.of(der)
    }
}
