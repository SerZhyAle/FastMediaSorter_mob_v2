package com.sza.fastmediasorter.core.network

import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

class LegacyIsrgTrustManagerTest {

    @Test
    fun `loadIsrgRootCertificate parses ISRG Root X1`() {
        val cert = LegacyIsrgTrustManager.loadIsrgRootCertificate()
        assertTrue(cert.subjectX500Principal.name.contains("ISRG Root X1"))
    }

    @Test
    fun `compositeTrustManager falls back to secondary on primary CertificateException`() {
        var fallbackCalled = false
        val primary = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                throw CertificateException("missing anchor")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val fallback = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                fallbackCalled = true
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val composite = LegacyIsrgTrustManager.CompositeX509TrustManager(primary, fallback)
        composite.checkServerTrusted(emptyArray(), "RSA")
        assertTrue(fallbackCalled)
    }

    @Test(expected = CertificateException::class)
    fun `compositeTrustManager throws when both primary and fallback reject`() {
        val rejecting = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                throw CertificateException("untrusted")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val composite = LegacyIsrgTrustManager.CompositeX509TrustManager(rejecting, rejecting)
        composite.checkServerTrusted(emptyArray(), "RSA")
    }
}
