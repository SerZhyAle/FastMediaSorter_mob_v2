package com.sza.fastmediasorter.data.broadcast.exchange

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

/**
 * The JVM suite shares one fresh P-256 leaf so its pin and server key agree without using Android Keystore.
 */
object TunnelTestIdentity {
    private const val ALIAS = "tunnel"
    private const val KEYTOOL_TIMEOUT_SECONDS = 15L
    private val PASSWORD = "changeit".toCharArray()

    private val store: KeyStore by lazy(::createStore)

    val leaf: X509Certificate get() = store.getCertificate(ALIAS) as X509Certificate

    val pin: String get() = BroadcastTunnelTls.pinOf(leaf)

    fun context(): SSLContext {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(store, PASSWORD)
        }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }

    private fun createStore(): KeyStore {
        val directory = Files.createTempDirectory("tunnel-test-identity")
        val storePath = directory.resolve("identity.p12")
        try {
            generateIdentity(storePath)
            return KeyStore.getInstance("PKCS12").apply {
                Files.newInputStream(storePath).use { load(it, PASSWORD) }
            }
        } finally {
            Files.deleteIfExists(storePath)
            Files.delete(directory)
        }
    }

    private fun generateIdentity(storePath: Path) {
        val executable = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
        val keytool = Path.of(System.getProperty("java.home"), "bin", executable)
        val process = ProcessBuilder(
            keytool.toString(),
            "-genkeypair",
            "-alias",
            ALIAS,
            "-keyalg",
            "EC",
            "-groupname",
            "secp256r1",
            "-dname",
            "CN=localhost",
            "-validity",
            "1",
            "-storetype",
            "PKCS12",
            "-keystore",
            storePath.toString(),
            "-storepass",
            String(PASSWORD),
            "-noprompt",
        ).redirectErrorStream(true)
            // Unit tests compile against android.jar, whose ProcessBuilder has no Redirect.DISCARD; this
            // is the same null device the desktop JDK uses for it.
            .redirectOutput(File(if (File.separatorChar == '\\') "NUL" else "/dev/null"))
            .start()
        try {
            check(process.waitFor(KEYTOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "keytool timed out" }
            check(process.exitValue() == 0) { "keytool exited with ${process.exitValue()}" }
        } finally {
            if (process.isAlive) {
                process.destroyForcibly().waitFor()
            }
        }
    }
}

class BroadcastTunnelTlsTest {

    private val outer = ServerSocket(0, 1, InetAddress.getLoopbackAddress())

    @After
    fun tearDown() {
        outer.close()
    }

    @Test
    fun `the tunnel pin is the SHA256 form of the exchange certificate fingerprint`() {
        val pin = BroadcastTunnelTls.pinOf(TunnelTestIdentity.leaf)

        assertEquals(ExchangeCertificateFingerprint.of(TunnelTestIdentity.leaf.encoded), pin)
        assertTrue(pin, Regex("SHA256:[A-Za-z0-9+/]{43}").matches(pin))
    }

    @Test
    fun `the pinned leaf carries clear bytes both ways through the tunnel`() {
        serveUppercaseEcho()

        val answer = Socket(InetAddress.getLoopbackAddress(), outer.localPort).use { stream ->
            stream.soTimeout = TIMEOUT_MS
            val tls = BroadcastTunnelTls.connect(
                TunnelTestIdentity.pin,
                stream.getInputStream(),
                stream.getOutputStream(),
                stream,
            )
            tls.getOutputStream().apply {
                write(PAYLOAD.toByteArray())
                flush()
            }
            String(readExactly(tls, PAYLOAD.length))
        }

        assertEquals(PAYLOAD.uppercase(), answer)
    }

    @Test
    fun `a leaf with another pin is refused`() {
        serveUppercaseEcho()

        Socket(InetAddress.getLoopbackAddress(), outer.localPort).use { stream ->
            stream.soTimeout = TIMEOUT_MS
            assertThrows(BroadcastTunnelTrustException::class.java) {
                BroadcastTunnelTls.connect(OTHER_PIN, stream.getInputStream(), stream.getOutputStream(), stream)
            }
        }
    }

    private fun serveUppercaseEcho() {
        thread(isDaemon = true) {
            runCatching {
                val stream = outer.accept()
                val tls = BroadcastTunnelTls.serve(
                    TunnelTestIdentity.context(),
                    stream.getInputStream(),
                    stream.getOutputStream(),
                    stream,
                )
                tls.use {
                    val asked = String(readExactly(it, PAYLOAD.length))
                    it.getOutputStream().apply {
                        write(asked.uppercase().toByteArray())
                        flush()
                    }
                }
            }
        }
    }

    private fun readExactly(socket: Socket, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val read = socket.getInputStream().read(buffer, filled, length - filled)
            if (read < 0) throw IOException("stream ended after $filled bytes")
            filled += read
        }
        return buffer
    }

    private companion object {
        const val PAYLOAD = "get /live"
        const val TIMEOUT_MS = 10_000
        const val OTHER_PIN = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    }
}
