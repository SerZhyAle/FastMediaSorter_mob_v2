package com.sza.fastmediasorter.core.network

import android.content.Context
import android.os.Build
import com.sza.fastmediasorter.R
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.InputStream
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
 * Adds Let's Encrypt ISRG Root X1 trust to OkHttp on Android 6 (API 23), where the platform ignores
 * network_security_config.xml. Android 7 gets the same certificate file from that config, which covers every
 * TLS client of the app; from Android 7.1.1 the system trust store carries the root itself.
 */
object LegacyIsrgTrustManager {

    private const val TLS_PROTOCOL = "TLS"
    private const val CERT_TYPE_X509 = "X.509"
    private const val ALIAS_ISRG_ROOT_X1 = "isrg_root_x1"

    fun applyIfNeeded(context: Context, builder: OkHttpClient.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) return
        try {
            val isrgRoot = context.resources.openRawResource(R.raw.isrg_root_x1).use(::loadIsrgRootCertificate)
            val trustManager = CompositeX509TrustManager(platformTrustManager(), isrgTrustManager(isrgRoot))
            val sslContext = SSLContext.getInstance(TLS_PROTOCOL)
            sslContext.init(null, arrayOf<TrustManager>(trustManager), null)
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
        } catch (e: GeneralSecurityException) {
            Timber.w(e, "LegacyIsrgTrustManager: failed to install ISRG Root X1 trust manager")
        }
    }

    internal fun loadIsrgRootCertificate(source: InputStream): X509Certificate =
        CertificateFactory.getInstance(CERT_TYPE_X509).generateCertificate(source) as X509Certificate

    private fun platformTrustManager(): X509TrustManager = trustManagerFor(null)

    private fun isrgTrustManager(isrgRoot: X509Certificate): X509TrustManager {
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry(ALIAS_ISRG_ROOT_X1, isrgRoot)
        }
        return trustManagerFor(keyStore)
    }

    private fun trustManagerFor(keyStore: KeyStore?): X509TrustManager {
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
