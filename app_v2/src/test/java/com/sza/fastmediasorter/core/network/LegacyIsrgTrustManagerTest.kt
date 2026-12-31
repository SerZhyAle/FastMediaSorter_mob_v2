package com.sza.fastmediasorter.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager
import javax.xml.parsers.DocumentBuilderFactory

class LegacyIsrgTrustManagerTest {

    @Test
    fun `bundled certificate is the published ISRG Root X1`() {
        val cert = File(resDir(), ISRG_ROOT_FILE).inputStream().use(LegacyIsrgTrustManager::loadIsrgRootCertificate)

        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        assertEquals(ISRG_ROOT_X1_SHA256, digest.joinToString("") { "%02X".format(it) })
        assertTrue(cert.subjectX500Principal.name.contains("ISRG Root X1"))
        cert.verify(cert.publicKey)
    }

    @Test
    fun `every release trust list on Android 7 carries the bundled root`() {
        val lists = trustLists(config(ANDROID_7_CONFIG)).filter { it.parentNode.nodeName != DEBUG_OVERRIDES }

        assertTrue("base-config declares no trust list", lists.any { it.parentNode.nodeName == "base-config" })
        val incomplete = lists.map(::anchorSources).filterNot { it.containsAll(listOf("system", ISRG_ANCHOR)) }
        assertEquals(emptyList<List<String>>(), incomplete)
    }

    /** An inline anchor there would turn off the Certificate Transparency check Android 17 makes by default. */
    @Test
    fun `newer Android versions get no inline anchor`() {
        val inline = trustLists(config(MODERN_CONFIG)).flatMap(::anchorSources).filter { it.startsWith("@") }

        assertEquals(emptyList<String>(), inline)
    }

    @Test
    fun `the two network configurations differ only in the bundled root`() {
        assertEquals(rulesWithoutBundledRoot(MODERN_CONFIG), rulesWithoutBundledRoot(ANDROID_7_CONFIG))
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

    private fun config(path: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(resDir(), path)).documentElement

    private fun trustLists(root: Element): List<Element> {
        val nodes = root.getElementsByTagName(TRUST_ANCHORS)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun anchorSources(trustList: Element): List<String> =
        childElements(trustList).map { it.getAttribute("src") }

    /** A base trust list of the system store alone is the platform default, so it equals a missing one. */
    private fun rulesWithoutBundledRoot(path: String): String {
        val root = config(path)
        trustLists(root).forEach { list ->
            childElements(list).filter { it.getAttribute("src") == ISRG_ANCHOR }.forEach { list.removeChild(it) }
            if (list.parentNode.nodeName == "base-config" && anchorSources(list) == listOf("system")) {
                list.parentNode.removeChild(list)
            }
        }
        return describe(root)
    }

    // The tools attributes steer lint only and are stripped from the packaged file, so they are no rule.
    private fun describe(element: Element): String {
        val attributes = (0 until element.attributes.length).map { element.attributes.item(it) }
            .filterNot { it.nodeName.startsWith(TOOLS_PREFIX) || it.nodeName == TOOLS_NAMESPACE }
            .map { it.toString() }
            .sorted()
        val children = childElements(element).map(::describe)
        val content = if (children.isEmpty()) element.textContent.trim() else children.joinToString("\n")
        return "<${element.nodeName} $attributes>$content</${element.nodeName}>"
    }

    private fun childElements(parent: Node): List<Element> =
        (0 until parent.childNodes.length).map { parent.childNodes.item(it) }.filterIsInstance<Element>()

    private fun resDir(): File =
        listOf(File("src/main/res"), File("app_v2/src/main/res")).first { it.isDirectory }

    private companion object {
        const val ISRG_ROOT_FILE = "raw/isrg_root_x1.der"
        const val ISRG_ROOT_X1_SHA256 = "96BCEC06264976F37460779ACF28C5A7CFE8A3C0AAE11A8FFCEE05C0BDDF08C6"
        const val ISRG_ANCHOR = "@raw/isrg_root_x1"
        const val ANDROID_7_CONFIG = "xml/network_security_config.xml"
        const val MODERN_CONFIG = "xml-v26/network_security_config.xml"
        const val TRUST_ANCHORS = "trust-anchors"
        const val DEBUG_OVERRIDES = "debug-overrides"
        const val TOOLS_PREFIX = "tools:"
        const val TOOLS_NAMESPACE = "xmlns:tools"
    }
}
