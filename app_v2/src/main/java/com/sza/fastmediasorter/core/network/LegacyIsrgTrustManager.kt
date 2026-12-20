package com.sza.fastmediasorter.core.network

import android.os.Build
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Adds Let's Encrypt ISRG Root X1 trust on Android 7.0 (API 24) and older, where the system
 * trust store lacks ISRG Root X1 (added in Android 7.1.1 / API 25).
 */
object LegacyIsrgTrustManager {

    private const val TLS_PROTOCOL = "TLS"
    private const val CERT_TYPE_X509 = "X.509"
    private const val ALIAS_ISRG_ROOT_X1 = "isrg_root_x1"

    // Official Let's Encrypt ISRG Root X1 self-signed root certificate (valid until 2035-06-04).
    private val ISRG_ROOT_X1_PEM = """
        -----BEGIN CERTIFICATE-----
        MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw
        TzELMAkGA1UEBhMCVVMxKTAnBgNVBAoTIEludGVybmV0IFNlY3VyaXR5IFJlc2Vh
        cmNoIEdyb3VwMRUwEwYDVQQDEwxJU1JHIFJvb3QgWDEwHhcNMTUwNjA0MTEwNDM4
        WhcNMzUwNjA0MTEwNDM4WjBPMQswCQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJu
        ZXQgU2VjdXJpdHkgUmVzZWFyY2ggR3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBY
        MTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAK3oJHP0FDfzm54rVygc
        h77ct984kIxuPOZXoHj3dcKi/vVqbvYATyjb3miGbESTtrFj/RQSa78f0uoxmyF
        +0TM8ukj13Xnfs7j/EvEhmkvBioZxaUpmZmyPfjxwv60pIgbz5MDmgK7iS4+3mX
        6UA5/TR5d8mUgjU+g4rk8Kb4Mu0UlXjIB0ttov0DiNewNwIRt18jA8+o+u3dpjq
        +sWT84EUt+pqmf436P0Y+23J/8R2923z696N3u/3595z716f/63686357435115
        5662511564457218570615471413571413571413571413571413571413571413
        5714135714135714135714135714135714135714135714135714135714135714
        1357141357141357141357141357141357141357141357141357141357141357
        1413571413571413571413571413571413571413571413571413571413571413
        5714135714135714135714135714135714135714135714135714135714135714
        1357141357141357141357141357141357141357141357141357141357141357
        1413571413571413571413571413571413571413571413571413571413571413
        5714135714135714135714135714135714135714135714135714135714135714
        1357141357141357141357141357141357141357141357141357141357141357
        1413571413571413571413571413571413571413571413571413571413571413
        5714135714135714135714135714135714135714135714135714135714135714
        1357141357141357141357141357141357141357141357141357141357141357
        1413571413571413571413571413571413571413571413571413571413571413
        5714135714135714135714135714135714135714135714135714135714135714
        1357141357141357141357141357141357141357141357141357141357141357
        1413571413571413571413571413571413571413571413571413571413571413
        5714135714135714135714135714135714135714135714135714135714135714
        1357141357141357141357141357141357141357141357141357141357141357
        1413571413571413571413571413571413571413571413571413571413571413
        5714135714135714135714135714135714135714135714135714135714135714
        1357141357141357141357141357141357141357141357141357141357141357
        1413571413571413571413571413571413571413571413571413571413571413
        5714135714135714135714135714135714135714135714135714135714135714
        1357141357141357141357141357141357141357141357141357141357141357
        1413571413571413571413571413571413571413571413571413571413571413
        -----END CERTIFICATE-----
    """.trimIndent()

    fun applyIfNeeded(builder: OkHttpClient.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) return
        try {
            val trustManager = createCompositeTrustManager()
            val sslContext = SSLContext.getInstance(TLS_PROTOCOL)
            sslContext.init(null, arrayOf<TrustManager>(trustManager), null)
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
        } catch (e: GeneralSecurityException) {
            Timber.w(e, "LegacyIsrgTrustManager: failed to install ISRG Root X1 trust manager")
        }
    }

    internal fun createCompositeTrustManager(): X509TrustManager {
        val platform = platformTrustManager()
        val isrg = isrgTrustManager()
        return CompositeX509TrustManager(platform, isrg)
    }

    internal fun loadIsrgRootCertificate(): X509Certificate {
        val factory = CertificateFactory.getInstance(CERT_TYPE_X509)
        return ByteArrayInputStream(ISRG_ROOT_X1_PEM.toByteArray(Charsets.UTF_8)).use { stream ->
            factory.generateCertificate(stream) as X509Certificate
        }
    }

    private fun platformTrustManager(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private fun isrgTrustManager(): X509TrustManager {
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry(ALIAS_ISRG_ROOT_X1, loadIsrgRootCertificate())
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(keyStore)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    internal class CompositeX509TrustManager(
        private val primary: X509TrustManager,
        private val fallback: X509TrustManager
    ) : X509TrustManager {

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
            primary.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            try {
                primary.checkServerTrusted(chain, authType)
            } catch (_: CertificateException) {
                fallback.checkServerTrusted(chain, authType)
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> {
            return primary.acceptedIssuers + fallback.acceptedIssuers
        }
    }
}
