package com.sza.fastmediasorter.data.remote.sftp

import com.jcraft.jsch.JSchException
import com.sza.fastmediasorter.data.network.exceptions.NetworkPinRefusedException
import com.sza.fastmediasorter.domain.model.ExchangeAttachPlanner
import com.sza.fastmediasorter.domain.model.ExchangePinAttempt
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.SftpPairingPayload
import com.sza.fastmediasorter.domain.usecase.exchange.VerifyExchangePinUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.keyboard.InteractiveChallenge
import org.apache.sshd.server.auth.keyboard.KeyboardInteractiveAuthenticator
import org.apache.sshd.server.session.ServerSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies the first FMSAND-5606 acceptance criterion: one typed PIN sends exactly one proof
 * to the SSH server and surfaces as [NetworkPinRefusedException] / [ExchangePinAttempt.REFUSED].
 */
class SftpRootProofSingleAttemptServerTest {

    @Test
    fun `refused PIN sends exactly one keyboard-interactive proof per handshake`() = runBlocking {
        val attempts = AtomicInteger(0)
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        val fingerprint = KeyUtils.getFingerPrint(keyPair.public)
        val server = SshServer.setUpDefaultServer().apply {
            host = LOOPBACK
            port = 0
            keyPairProvider = KeyPairProvider.wrap(keyPair)
            keyboardInteractiveAuthenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String,
                    subMethods: String,
                ): InteractiveChallenge = InteractiveChallenge().apply {
                    addPrompt("Resource", false)
                    addPrompt("Password", false)
                    addPrompt("PIN", false)
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean {
                    attempts.incrementAndGet()
                    return false
                }
            }
        }
        server.start()
        try {
            val pool = SftpConnectionPool()
            val info = SftpClient.SftpConnectionInfo(
                host = LOOPBACK,
                port = server.port,
                username = USER,
                password = PASSWORD,
                expectedFingerprint = fingerprint,
                rootProof = SftpRootProof(ROOT_NAME, WRONG_PIN),
            )

            val result = pool.withConnection(info) { Result.success(Unit) }

            assertEquals(1, attempts.get())
            assertTrue(result.exceptionOrNull() is NetworkPinRefusedException)
        } finally {
            server.stop(true)
        }
    }

    @Test
    fun `too-many-authentication-failures disconnect on rootProof counts as PIN refusal`() {
        val disconnect = JSchException("SSH_MSG_DISCONNECT: 2 Too many authentication failures")

        assertTrue(SftpConnectionPool.isRootProofAuthRefusal(disconnect))
        assertTrue(SftpConnectionPool.isRootProofAuthRefusal(IOException("wrapped", disconnect)))
    }

    @Test
    fun `VerifyExchangePinUseCase stops on first host refusal and reports REFUSED`() = runBlocking {
        val sftp = mockk<SftpClient>()
        val proofs = mockk<SftpRootProofRegistry>(relaxed = true)
        val access = ExchangeAttachPlanner.Access(
            payload = SftpPairingPayload(
                hosts = listOf("192.168.1.10", "10.0.0.2"),
                port = DEFAULT_PORT,
                username = USER,
                password = PASSWORD,
                hostKeyFingerprint = "SHA256:fp",
            ),
            pin = "SHA256:fp",
            path = "sftp://192.168.1.10:22/Music",
            altPaths = listOf(HostPort("10.0.0.2", DEFAULT_PORT)),
            proofRoot = ROOT_NAME,
        )
        coEvery { sftp.verifyRootProof(any(), ROOT_NAME, WRONG_PIN) } returns
            Result.failure(IOException("wrapped", NetworkPinRefusedException()))

        val outcome = VerifyExchangePinUseCase(sftp, proofs)(access, WRONG_PIN)

        assertEquals(ExchangePinAttempt.REFUSED, outcome)
        coVerify(exactly = 1) { sftp.verifyRootProof(any(), ROOT_NAME, WRONG_PIN) }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val USER = "fms"
        const val PASSWORD = "shared-password"
        const val ROOT_NAME = "Music"
        const val WRONG_PIN = "0000"
        const val DEFAULT_PORT = 22
    }
}
