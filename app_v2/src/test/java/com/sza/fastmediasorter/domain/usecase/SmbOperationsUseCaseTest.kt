package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.db.CryptoHelper
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.network.model.SmbConnectionInfo
import com.sza.fastmediasorter.data.network.model.SmbFileInfo
import com.sza.fastmediasorter.data.network.model.SmbResult
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpEndpointResolver
import com.sza.fastmediasorter.data.remote.sftp.SftpFileListing
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM coverage for [SmbOperationsUseCase]. Covers connection-test result mapping, share-name
 * parsing, listing/result mapping (including private detectMediaType via [SmbOperationsUseCase.listFiles]),
 * credential lookups, and trash folder discovery/cleanup. A credential save that
 * encrypts needs CryptoHelper mocked, because the real one uses the Android Keystore.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SmbOperationsUseCaseTest {

    private val smbClient = mockk<SmbClient>()
    private val sftpClient = mockk<SftpClient>(relaxed = true)
    private val ftpClient = mockk<FtpClient>(relaxed = true)
    private val credentialsRepository = mockk<NetworkCredentialsRepository>(relaxed = true)

    // S1006: strict - the resolve() tests at the bottom assert the probe tests the resolver's winner;
    // no other test in this class reaches an SFTP call, so a stray resolve fails loudly here.
    private val endpointResolver = mockk<SftpEndpointResolver>()
    private lateinit var useCase: SmbOperationsUseCase

    @Before
    fun setup() {
        useCase = SmbOperationsUseCase(
            smbClient, sftpClient, ftpClient, credentialsRepository, endpointResolver,
            UnconfinedTestDispatcher(), mockk(relaxed = true),
        )
    }

    private fun smbCred() = NetworkCredentialsEntity(
        id = 1, credentialId = "c1", type = "SMB", server = "host", port = 445,
        username = "u", encryptedPassword = "", domain = "", shareName = "share", sshPrivateKey = null,
        accountId = "",
    )

    @Test
    fun `testConnection maps SMB success to Result success`() = runTest {
        coEvery { smbClient.testConnection(any(), any()) } returns SmbResult.Success("ok")

        val result = useCase.testConnection("host", "share/sub", "u", "p")

        assertTrue(result.isSuccess)
        assertEquals("ok", result.getOrNull())
    }

    @Test
    fun `testConnection splits share and subpath`() = runTest {
        val captured = mutableListOf<SmbConnectionInfo>()
        coEvery { smbClient.testConnection(capture(captured), any()) } returns SmbResult.Success("ok")

        useCase.testConnection("host", "myshare\\folder\\deep", "u", "p")

        // Backslashes normalized; only the first segment is the share name.
        assertEquals("myshare", captured.first().shareName)
    }

    @Test
    fun `testConnection maps error to failure preserving exception`() = runTest {
        val boom = IllegalStateException("denied")
        coEvery { smbClient.testConnection(any(), any()) } returns SmbResult.Error("denied", boom)

        val result = useCase.testConnection("host", "share", "u", "p")

        assertTrue(result.isFailure)
        assertEquals(boom, result.exceptionOrNull())
    }

    @Test
    fun `listShares maps success`() = runTest {
        coEvery { smbClient.listShares(any(), any(), any(), any(), any()) } returns
            SmbResult.Success(listOf("A", "B"))

        val result = useCase.listShares("host")

        assertEquals(listOf("A", "B"), result.getOrNull())
    }

    @Test
    fun `scanMediaFiles maps SmbFileInfo and detects media types from extension`() = runTest {
        coEvery { smbClient.scanMediaFiles(any(), any(), any(), any(), any(), any()) } returns
            SmbResult.Success(
                listOf(
                    SmbFileInfo("photo.jpg", "/photo.jpg", false, 10, 0),
                    SmbFileInfo("clip.mp4", "/clip.mp4", false, 20, 0),
                    SmbFileInfo("song.mp3", "/song.mp3", false, 30, 0),
                    SmbFileInfo("anim.gif", "/anim.gif", false, 40, 0),
                ),
            )

        val files = useCase.scanMediaFiles("host", "share", "", "u", "p").getOrThrow()

        assertEquals(MediaType.IMAGE, files[0].type)
        assertEquals(MediaType.VIDEO, files[1].type)
        assertEquals(MediaType.AUDIO, files[2].type)
        assertEquals(MediaType.GIF, files[3].type)
    }

    @Test
    fun `listFiles filters out directories`() = runTest {
        coEvery { credentialsRepository.getByCredentialId("c1") } returns smbCred()
        coEvery { smbClient.listFiles(any(), any()) } returns SmbResult.Success(
            listOf(
                SmbFileInfo("dir", "/dir", true, 0, 0),
                SmbFileInfo("a.png", "/a.png", false, 5, 0),
            ),
        )
        val resource = com.sza.fastmediasorter.testing.createMediaResource(
            type = ResourceType.SMB, credentialsId = "c1",
        )

        val files = useCase.listFiles(resource).getOrThrow()

        assertEquals(1, files.size)
        assertEquals("a.png", files.first().name)
    }

    @Test
    fun `listFiles fails when resource has no credentials`() = runTest {
        val resource = com.sza.fastmediasorter.testing.createMediaResource(
            type = ResourceType.SMB, credentialsId = null,
        )

        val result = useCase.listFiles(resource)

        assertTrue(result.isFailure)
    }

    @Test
    fun `getConnectionInfo returns info for SMB credential`() = runTest {
        coEvery { credentialsRepository.getByCredentialId("c1") } returns smbCred()

        val info = useCase.getConnectionInfo("c1").getOrThrow()

        assertEquals("host", info.server)
        assertEquals("share", info.shareName)
    }

    @Test
    fun `getConnectionInfo fails for non-SMB credential type`() = runTest {
        coEvery { credentialsRepository.getByCredentialId("c1") } returns smbCred().copy(type = "FTP")

        assertTrue(useCase.getConnectionInfo("c1").isFailure)
    }

    @Test
    fun `getConnectionInfo fails when credential missing`() = runTest {
        coEvery { credentialsRepository.getByCredentialId("c1") } returns null

        assertTrue(useCase.getConnectionInfo("c1").isFailure)
    }

    @Test
    fun `checkTrashFolders detects SMB trash dirs`() = runTest {
        coEvery { credentialsRepository.getByCredentialId("c1") } returns smbCred()
        coEvery { smbClient.listFiles(any(), any()) } returns SmbResult.Success(
            listOf(
                SmbFileInfo(".trash_user", "/.trash_user", true, 0, 0),
                SmbFileInfo("photo.jpg", "/photo.jpg", false, 1, 0),
            ),
        )

        val (hasTrash, names) = useCase.checkTrashFolders(
            ResourceType.SMB, "c1", "smb://host/share/sub",
        ).getOrThrow()

        assertTrue(hasTrash)
        assertEquals(listOf(".trash_user"), names)
    }

    @Test
    fun `checkTrashFolders returns false when none present`() = runTest {
        coEvery { credentialsRepository.getByCredentialId("c1") } returns smbCred()
        coEvery { smbClient.listFiles(any(), any()) } returns SmbResult.Success(
            listOf(SmbFileInfo("photo.jpg", "/photo.jpg", false, 1, 0)),
        )

        val (hasTrash, names) = useCase.checkTrashFolders(
            ResourceType.SMB, "c1", "smb://host/share",
        ).getOrThrow()

        assertFalse(hasTrash)
        assertTrue(names.isEmpty())
    }

    @Test
    fun `cleanupTrash deletes discovered SMB trash folders`() = runTest {
        coEvery { credentialsRepository.getByCredentialId("c1") } returns smbCred()
        coEvery { smbClient.listFiles(any(), any()) } returns SmbResult.Success(
            listOf(SmbFileInfo(".trash_a", "/.trash_a", true, 0, 0)),
        )
        coEvery { smbClient.deleteDirectory(any(), any()) } returns SmbResult.Success(Unit)

        val deleted = useCase.cleanupTrash(ResourceType.SMB, "c1", "smb://host/share").getOrThrow()

        assertEquals(1, deleted)
    }

    @Test
    fun `cleanupTrash short-circuits when no trash`() = runTest {
        coEvery { credentialsRepository.getByCredentialId("c1") } returns smbCred()
        coEvery { smbClient.listFiles(any(), any()) } returns SmbResult.Success(emptyList())

        val deleted = useCase.cleanupTrash(ResourceType.SMB, "c1", "smb://host/share").getOrThrow()

        assertEquals(0, deleted)
    }

    @Test
    fun `clearAllConnectionPools delegates to all clients`() = runTest {
        coEvery { smbClient.clearConnectionPool() } returns Unit

        useCase.clearAllConnectionPools()

        coVerify { smbClient.clearConnectionPool() }
        coVerify { sftpClient.disconnectAll() }
        coVerify { ftpClient.disconnect() }
    }

    private fun sftpKeyCred() = NetworkCredentialsEntity(
        id = 2, credentialId = "sftp1", type = "SFTP", server = "sftp.host", port = 22,
        username = "u", encryptedPassword = "enc-passphrase", domain = "", shareName = null,
        sshPrivateKey = "existing-key", accountId = "",
    )

    // S0987: the two non-destructive merge branches (preserve key on null, preserve password on blank)
    // never reach CryptoHelper.encrypt, so unlike the other credential-save paths they are JVM-testable.

    @Test
    fun `saveSftpCredentials preserves existing SSH key and passphrase when privateKey null (S0987)`() = runTest {
        coEvery { credentialsRepository.getAllByTypeServerAndPort("SFTP", "sftp.host", 22) } returns
            listOf(sftpKeyCred())

        val result = useCase.saveSftpCredentials("sftp.host", 22, "u", password = "imported-pw", privateKey = null)

        // Key and its passphrase are preserved and the incoming password dropped, so nothing is left to write.
        assertEquals("sftp1", result.getOrThrow())
        coVerify(exactly = 0) { credentialsRepository.update(any()) }
        coVerify(exactly = 0) { credentialsRepository.insert(any()) }
    }

    @Test
    fun `saveSftpCredentials preserves stored password when incoming password blank (S0987)`() = runTest {
        val pwCred = sftpKeyCred().copy(sshPrivateKey = null, encryptedPassword = "enc-pw")
        coEvery { credentialsRepository.getAllByTypeServerAndPort("SFTP", "sftp.host", 22) } returns listOf(pwCred)

        val result = useCase.saveSftpCredentials("sftp.host", 22, "u", password = "", privateKey = null)

        assertEquals("sftp1", result.getOrThrow())
        coVerify(exactly = 0) { credentialsRepository.update(any()) }
        coVerify(exactly = 0) { credentialsRepository.insert(any()) }
    }

    @Test
    fun `saveSftpCredentials writes a password only when it changed and retries a failed write`() = runTest {
        mockkObject(CryptoHelper)
        try {
            // Like AES-GCM, the same text never encrypts to the same value twice.
            var salt = 0
            every { CryptoHelper.encrypt(any()) } answers { "${salt++}:" + firstArg<String>() }
            every { CryptoHelper.decrypt(any()) } answers { firstArg<String>().substringAfter(':') }
            var row = sftpKeyCred().copy(sshPrivateKey = null, encryptedPassword = "x:old")
            coEvery { credentialsRepository.getAllByTypeServerAndPort("SFTP", "sftp.host", 22) } answers { listOf(row) }
            var diskFails = true
            coEvery { credentialsRepository.update(any()) } coAnswers {
                if (diskFails) {
                    diskFails = false
                    error("disk")
                }
                row = firstArg()
            }

            repeat(3) { assertEquals("sftp1", useCase.saveSftpCredentials("sftp.host", 22, "u", "old").getOrThrow()) }
            coVerify(exactly = 0) { credentialsRepository.update(any()) }
            verify(exactly = 1) { CryptoHelper.decrypt("x:old") }

            assertTrue(useCase.saveSftpCredentials("sftp.host", 22, "u", "new").isFailure)
            repeat(3) { assertEquals("sftp1", useCase.saveSftpCredentials("sftp.host", 22, "u", "new").getOrThrow()) }
            coVerify(exactly = 2) { credentialsRepository.update(any()) }
            assertEquals("new", row.encryptedPassword.substringAfter(':'))
        } finally {
            unmockkObject(CryptoHelper)
        }
    }

    // S5186: a blank password never reaches the keystore, so the insert branch stays JVM-testable too.

    @Test
    fun `saveSftpCredentials gives another user on the same host a row of its own`() = runTest {
        coEvery { credentialsRepository.getAllByTypeServerAndPort("SFTP", "sftp.host", 22) } returns
            listOf(sftpKeyCred())
        val inserted = mutableListOf<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.insert(capture(inserted)) } returns 3L

        val result = useCase.saveSftpCredentials("sftp.host", 22, "other", password = "")

        assertTrue(result.isSuccess)
        coVerify(exactly = 0) { credentialsRepository.update(any()) }
        assertEquals("other", inserted.single().username)
        assertEquals(result.getOrThrow(), inserted.single().credentialId)
        assertTrue(result.getOrThrow() != "sftp1")
    }

    @Test
    fun `saveSftpCredentials finds the same user's row behind another user's row`() = runTest {
        val otherUser = sftpKeyCred().copy(credentialId = "sftp0", username = "other")
        coEvery { credentialsRepository.getAllByTypeServerAndPort("SFTP", "sftp.host", 22) } returns
            listOf(otherUser, sftpKeyCred())

        val result = useCase.saveSftpCredentials("sftp.host", 22, "u", password = "")

        assertEquals("sftp1", result.getOrThrow())
        coVerify(exactly = 0) { credentialsRepository.update(any()) }
        coVerify(exactly = 0) { credentialsRepository.insert(any()) }
    }

    @Test
    fun `saveFtpCredentials keeps the stored password of the same user on a blank input`() = runTest {
        val ftpCred = sftpKeyCred().copy(
            credentialId = "ftp1",
            type = "FTP",
            port = 21,
            encryptedPassword = "enc-ftp",
            sshPrivateKey = null,
        )
        coEvery { credentialsRepository.getAllByTypeServerAndPort("FTP", "sftp.host", 21) } returns listOf(ftpCred)
        val captured = mutableListOf<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.update(capture(captured)) } returns Unit

        val result = useCase.saveFtpCredentials("sftp.host", 21, "u", password = "")

        assertEquals("ftp1", result.getOrThrow())
        assertEquals("enc-ftp", captured.single().encryptedPassword)
    }

    @Test
    fun `saveCredentials matches the SMB user case-insensitively and keeps password and domain`() = runTest {
        val stored = smbCred().copy(
            username = "User",
            encryptedPassword = "enc-smb",
            domain = "WORKGROUP",
        )
        coEvery { credentialsRepository.getAllByTypeServerAndPort("SMB", "host", 445) } returns listOf(stored)
        val captured = mutableListOf<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.update(capture(captured)) } returns Unit

        val result = useCase.saveCredentials("host", "share/sub", "user", password = "", domain = "", port = 445)

        assertEquals("c1", result.getOrThrow())
        assertEquals("enc-smb", captured.single().encryptedPassword)
        assertEquals("WORKGROUP", captured.single().domain)
    }

    // S4232: the scheduled run's reachability probe rides this use case, and the resolve() call is
    // what makes a multi-path record (LAN primary, exchange tunnel alternate) test the live path
    // instead of the dead stored one. Since S1006 the call exists in production; these tests are
    // what keeps it there.

    @Test
    fun `testSftpConnection resolves the path group and tests the winner password path`() = runTest {
        coEvery { endpointResolver.resolve("lan-host", 2222) } returns HostPort("tunnel-host", 2222)
        coEvery { sftpClient.testConnection("tunnel-host", 2222, "u", "p", null) } returns Result.success("fp")

        val result = useCase.testSftpConnection("lan-host", 2222, "u", "p").getOrThrow()

        assertEquals("fp", result.presentedFingerprint)
        assertTrue(result.message.contains("tunnel-host"))
        coVerify(exactly = 1) { sftpClient.testConnection("tunnel-host", 2222, "u", "p", null) }
        coVerify(exactly = 0) { sftpClient.testConnection("lan-host", any(), any(), any(), any()) }
    }

    @Test
    fun `testSftpConnection resolves the path group and tests the winner key path`() = runTest {
        coEvery { endpointResolver.resolve("lan-host", 2222) } returns HostPort("tunnel-host", 2222)
        coEvery {
            sftpClient.testConnectionWithPrivateKey("tunnel-host", 2222, "u", "key", null, null)
        } returns Result.success("fp")

        useCase.testSftpConnection("lan-host", 2222, "u", password = "p", privateKey = "key").getOrThrow()

        coVerify(exactly = 1) {
            sftpClient.testConnectionWithPrivateKey("tunnel-host", 2222, "u", "key", null, null)
        }
    }

    @Test
    fun `testSftpConnection maps a failed resolved test to failure`() = runTest {
        coEvery { endpointResolver.resolve("lan-host", 2222) } returns HostPort("tunnel-host", 2222)
        coEvery { sftpClient.testConnection("tunnel-host", 2222, "u", "p", null) } returns
            Result.failure(IllegalStateException("refused"))

        val result = useCase.testSftpConnection("lan-host", 2222, "u", "p")

        assertTrue(result.isFailure)
    }

    @Test
    fun `saveSftpCredentials encrypts privateKey on update`() = runTest {
        mockkObject(CryptoHelper)
        try {
            val pem = "-----" + "BEGIN OPENSSH PRIVATE KEY-----\nnew\n-----END OPENSSH PRIVATE KEY-----"
            every { CryptoHelper.encrypt(pem) } returns "enc-new-key"
            every { CryptoHelper.encrypt("passphrase") } returns "enc-pass"
            coEvery { credentialsRepository.getAllByTypeServerAndPort("SFTP", "sftp.host", 22) } returns
                listOf(sftpKeyCred())
            val updated = mutableListOf<NetworkCredentialsEntity>()
            coEvery { credentialsRepository.update(capture(updated)) } returns Unit

            val result = useCase.saveSftpCredentials("sftp.host", 22, "u", password = "passphrase", privateKey = pem)

            assertEquals("sftp1", result.getOrThrow())
            assertEquals("enc-new-key", updated.single().sshPrivateKey)
            assertEquals("enc-pass", updated.single().encryptedPassword)
        } finally {
            unmockkObject(CryptoHelper)
        }
    }

    @Test
    fun `saveSftpCredentials fails without writing when privateKey encryption returns null`() = runTest {
        mockkObject(CryptoHelper)
        try {
            val pem = "-----" + "BEGIN OPENSSH PRIVATE KEY-----\nnew\n-----END OPENSSH PRIVATE KEY-----"
            every { CryptoHelper.encrypt(pem) } returns null
            every { CryptoHelper.encrypt("passphrase") } returns "enc-pass"
            coEvery { credentialsRepository.getAllByTypeServerAndPort("SFTP", "sftp.host", 22) } returns
                listOf(sftpKeyCred())

            val result = useCase.saveSftpCredentials("sftp.host", 22, "u", password = "passphrase", privateKey = pem)

            assertTrue(result.isFailure)
            coVerify(exactly = 0) { credentialsRepository.update(any()) }
        } finally {
            unmockkObject(CryptoHelper)
        }
    }

    @Test
    fun `saveSftpCredentials encrypts legacy plaintext key when privateKey is null`() = runTest {
        mockkObject(CryptoHelper)
        try {
            val legacyPem = "-----" + "BEGIN OPENSSH PRIVATE KEY-----\nlegacy\n-----END OPENSSH PRIVATE KEY-----"
            val legacyRow = sftpKeyCred().copy(sshPrivateKey = legacyPem, encryptedPassword = "enc-passphrase")
            every { CryptoHelper.encrypt(legacyPem) } returns "enc-legacy-key"
            coEvery { credentialsRepository.getAllByTypeServerAndPort("SFTP", "sftp.host", 22) } returns
                listOf(legacyRow)
            val updated = mutableListOf<NetworkCredentialsEntity>()
            coEvery { credentialsRepository.update(capture(updated)) } returns Unit

            val result = useCase.saveSftpCredentials("sftp.host", 22, "u", password = "", privateKey = null)

            assertEquals("sftp1", result.getOrThrow())
            assertEquals("enc-legacy-key", updated.single().sshPrivateKey)
            assertEquals("enc-passphrase", updated.single().encryptedPassword)
        } finally {
            unmockkObject(CryptoHelper)
        }
    }

    @Test
    fun `saveSftpCredentials insert fails when privateKey encryption returns null`() = runTest {
        mockkObject(CryptoHelper)
        try {
            val pem = "-----" + "BEGIN OPENSSH PRIVATE KEY-----\nnew\n-----END OPENSSH PRIVATE KEY-----"
            every { CryptoHelper.encrypt(pem) } returns null
            every { CryptoHelper.encrypt("pass") } returns "enc-pass"
            coEvery { credentialsRepository.getAllByTypeServerAndPort("SFTP", "sftp.host", 22) } returns emptyList()

            val result = useCase.saveSftpCredentials("sftp.host", 22, "u", password = "pass", privateKey = pem)

            assertTrue(result.isFailure)
            coVerify(exactly = 0) { credentialsRepository.insert(any()) }
        } finally {
            unmockkObject(CryptoHelper)
        }
    }

    @Test
    fun `checkTrashFolders and cleanupTrash pass decryptedSshPrivateKey to sftpClient`() = runTest {
        mockkObject(CryptoHelper)
        try {
            val decryptedKey = "-----" + "BEGIN OPENSSH PRIVATE KEY-----\nplain\n-----END OPENSSH PRIVATE KEY-----"
            val cred = sftpKeyCred().copy(sshPrivateKey = "enc-key", encryptedPassword = "")
            every { CryptoHelper.decrypt("enc-key") } returns decryptedKey
            coEvery { credentialsRepository.getByCredentialId("sftp1") } returns cred
            val listInfo = mutableListOf<SftpClient.SftpConnectionInfo>()
            coEvery { sftpClient.listFiles(capture(listInfo), any()) } returns Result.success(
                listOf(SftpFileListing("/media/.trash_1", 0L, true, 0L))
            )
            val deleteInfo = mutableListOf<SftpClient.SftpConnectionInfo>()
            coEvery { sftpClient.deleteDirectory(capture(deleteInfo), any()) } returns Result.success(Unit)

            val (hasTrash, folders) = useCase.checkTrashFolders(
                ResourceType.SFTP,
                "sftp1",
                "sftp://sftp.host:22/media"
            ).getOrThrow()
            val deleted = useCase.cleanupTrash(
                ResourceType.SFTP,
                "sftp1",
                "sftp://sftp.host:22/media"
            ).getOrThrow()

            assertTrue(hasTrash)
            assertEquals(listOf("/media/.trash_1"), folders)
            assertEquals(1, deleted)
            assertTrue(listInfo.all { it.privateKey == decryptedKey })
            assertEquals(decryptedKey, deleteInfo.single().privateKey)
        } finally {
            unmockkObject(CryptoHelper)
        }
    }
}
