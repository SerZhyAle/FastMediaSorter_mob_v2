package com.sza.fastmediasorter.data.local.db

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM coverage for SSH private key detection, legacy migration helper,
 * and [NetworkCredentialsEntity.decryptedSshPrivateKey].
 */
class NetworkCredentialsEntityTest {

    @Before
    fun setup() {
        mockkObject(CryptoHelper)
    }

    @After
    fun tearDown() {
        unmockkObject(CryptoHelper)
    }

    private fun sftpEntity(sshKey: String?) = NetworkCredentialsEntity(
        id = 1L,
        credentialId = "cred-sftp-1",
        type = "SFTP",
        server = "host",
        port = 22,
        username = "user",
        encryptedPassword = "",
        sshPrivateKey = sshKey
    )

    @Test
    fun `isPlaintextSshPrivateKey recognizes PEM, SSH2, PuTTY and leading BOM`() {
        assertTrue(NetworkCredentialsEntity.isPlaintextSshPrivateKey(PEM_KEY))
        assertTrue(NetworkCredentialsEntity.isPlaintextSshPrivateKey("  \n\uFEFF  $PEM_KEY"))
        assertTrue(NetworkCredentialsEntity.isPlaintextSshPrivateKey(SSH2_KEY))
        assertTrue(NetworkCredentialsEntity.isPlaintextSshPrivateKey(PUTTY_KEY))
        assertFalse(NetworkCredentialsEntity.isPlaintextSshPrivateKey(null))
        assertFalse(NetworkCredentialsEntity.isPlaintextSshPrivateKey(""))
        assertFalse(NetworkCredentialsEntity.isPlaintextSshPrivateKey("   "))
        assertFalse(NetworkCredentialsEntity.isPlaintextSshPrivateKey("YWJjZGVmZ2hpamtsbW5vcA=="))
    }

    @Test
    fun `decryptedSshPrivateKey decrypts ciphertext via CryptoHelper`() {
        every { CryptoHelper.decrypt("enc-key") } returns PEM_KEY

        val result = sftpEntity("enc-key").decryptedSshPrivateKey

        assertEquals(PEM_KEY, result)
        verify(exactly = 1) { CryptoHelper.decrypt("enc-key") }
    }

    @Test
    fun `decryptedSshPrivateKey returns null when CryptoHelper fails on ciphertext`() {
        every { CryptoHelper.decrypt("corrupt-cipher") } returns null

        val result = sftpEntity("corrupt-cipher").decryptedSshPrivateKey

        assertNull(result)
        verify(exactly = 1) { CryptoHelper.decrypt("corrupt-cipher") }
    }

    @Test
    fun `decryptedSshPrivateKey returns legacy plaintext keys without calling CryptoHelper`() {
        assertEquals(PEM_KEY, sftpEntity(PEM_KEY).decryptedSshPrivateKey)
        assertEquals(SSH2_KEY, sftpEntity(SSH2_KEY).decryptedSshPrivateKey)
        assertEquals(PUTTY_KEY, sftpEntity(PUTTY_KEY).decryptedSshPrivateKey)
        verify(exactly = 0) { CryptoHelper.decrypt(any()) }
    }

    @Test
    fun `encryptSshPrivateKeyIfPlaintext encrypts only legacy plaintext keys`() {
        every { CryptoHelper.encrypt(PEM_KEY) } returns "enc-pem"

        assertNull(NetworkCredentialsEntity.encryptSshPrivateKeyIfPlaintext(null))
        assertEquals("already-enc", NetworkCredentialsEntity.encryptSshPrivateKeyIfPlaintext("already-enc"))
        assertEquals("enc-pem", NetworkCredentialsEntity.encryptSshPrivateKeyIfPlaintext(PEM_KEY))
        verify(exactly = 1) { CryptoHelper.encrypt(PEM_KEY) }
    }

    @Test
    fun `encryptSshPrivateKeyIfPlaintext keeps original value when encryption returns null`() {
        every { CryptoHelper.encrypt(PEM_KEY) } returns null

        assertEquals(PEM_KEY, NetworkCredentialsEntity.encryptSshPrivateKeyIfPlaintext(PEM_KEY))
    }

    private companion object {
        const val PEM_KEY = "-----" + "BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----"
        const val SSH2_KEY = "---- BEGIN SSH2 ENCRYPTED PRIVATE KEY ----\nabc\n---- END SSH2 ENCRYPTED PRIVATE KEY ----"
        const val PUTTY_KEY = "PuTTY-User-Key-File-3: ssh-ed25519"
    }
}
