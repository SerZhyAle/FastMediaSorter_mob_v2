package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.db.CryptoHelper
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceEditorMode
import com.sza.fastmediasorter.domain.model.ResourceFormData
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** S5181, S5190: which credential row a resource save writes. */
class PersistResourceCredentialsUseCaseTest {

    private val smbOperationsUseCase = mockk<SmbOperationsUseCase>(relaxed = true)
    private val credentialsRepository = mockk<NetworkCredentialsRepository>(relaxed = true)
    private val resourceRepository = mockk<ResourceRepository>(relaxed = true)
    private val useCase =
        PersistResourceCredentialsUseCase(smbOperationsUseCase, credentialsRepository, resourceRepository)

    private val sourceRow = NetworkCredentialsEntity(
        id = SOURCE_ROW_ID,
        credentialId = SOURCE_ID,
        type = "SFTP",
        server = SOURCE_HOST,
        port = SFTP_PORT,
        username = "alice",
        encryptedPassword = "enc:secret",
        sshPrivateKey = "key"
    )

    private val unchangedCopy = ResourceFormData(
        mode = ResourceEditorMode.COPY,
        type = ResourceType.SFTP,
        credentialsId = SOURCE_ID,
        host = SOURCE_HOST,
        port = SFTP_PORT,
        username = "alice",
        password = "secret",
        path = "/media"
    )

    private val unsharedEdit = unchangedCopy.copy(mode = ResourceEditorMode.EDIT, id = EDITED_ID)

    private val smbRow = sourceRow.copy(type = "SMB", port = SMB_PORT, shareName = "media", sshPrivateKey = null)

    private val smbEdit = unsharedEdit.copy(type = ResourceType.SMB, port = SMB_PORT, path = "media/photos")

    @Before
    fun setup() {
        // The real helper needs the Android Keystore.
        mockkObject(CryptoHelper)
        every { CryptoHelper.encrypt(any()) } answers { "enc:" + firstArg<String>() }
        every { CryptoHelper.decrypt(any()) } answers { firstArg<String>().removePrefix("enc:") }
        coEvery { credentialsRepository.getByCredentialId(SOURCE_ID) } returns sourceRow
        coEvery { resourceRepository.getAllResourcesSync() } returns listOf(resourceOnSourceRow(EDITED_ID))
    }

    @After
    fun tearDown() {
        unmockkObject(CryptoHelper)
    }

    @Test
    fun `copy pointed at another server and user leaves the source row untouched`() = runTest {
        val inserted = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.insert(capture(inserted)) } returns NEW_ROW_ID

        val result = useCase(unchangedCopy.copy(host = OTHER_HOST, username = "bob", password = "other"))

        coVerify(exactly = 0) { credentialsRepository.update(any()) }
        assertEquals(0L, inserted.captured.id)
        assertNotEquals(SOURCE_ID, inserted.captured.credentialId)
        assertEquals(inserted.captured.credentialId, result.credentialsId)
        assertEquals(OTHER_HOST, inserted.captured.server)
        assertEquals("bob", inserted.captured.username)
        assertEquals("enc:other", inserted.captured.encryptedPassword)
    }

    @Test
    fun `unchanged copy gets its own row with the same secret and key`() = runTest {
        val inserted = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.insert(capture(inserted)) } returns NEW_ROW_ID

        val result = useCase(unchangedCopy)

        assertNotEquals(SOURCE_ID, result.credentialsId)
        assertEquals("enc:secret", inserted.captured.encryptedPassword)
        assertEquals("key", inserted.captured.sshPrivateKey)
    }

    @Test
    fun `copy with a newly typed password drops the source key`() = runTest {
        val inserted = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.insert(capture(inserted)) } returns NEW_ROW_ID

        useCase(unchangedCopy.copy(password = "other"))

        assertNull(inserted.captured.sshPrivateKey)
    }

    @Test
    fun `copy without kept credentials never looks a row up by server key`() = runTest {
        val inserted = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.insert(capture(inserted)) } returns NEW_ROW_ID

        val result = useCase(unchangedCopy.copy(credentialsId = null, username = "bob", password = ""))

        assertEquals(inserted.captured.credentialId, result.credentialsId)
        assertEquals("", inserted.captured.encryptedPassword)
        assertNull(inserted.captured.sshPrivateKey)
        coVerify(exactly = 0) { smbOperationsUseCase.saveSftpCredentials(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { credentialsRepository.update(any()) }
    }

    @Test
    fun `edit still updates the resource's row in place`() = runTest {
        val updated = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.update(capture(updated)) } returns Unit

        val result = useCase(unsharedEdit.copy(username = "bob"))

        assertEquals(SOURCE_ID, result.credentialsId)
        assertEquals(SOURCE_ROW_ID, updated.captured.id)
        assertEquals("bob", updated.captured.username)
        coVerify(exactly = 0) { credentialsRepository.insert(any()) }
    }

    @Test
    fun `edit naming another user leaves a shared row untouched`() = runTest {
        shareSourceRow()
        val inserted = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.insert(capture(inserted)) } returns NEW_ROW_ID

        val result = useCase(unsharedEdit.copy(username = "bob"))

        coVerify(exactly = 0) { credentialsRepository.update(any()) }
        assertNotEquals(SOURCE_ID, result.credentialsId)
        assertEquals(inserted.captured.credentialId, result.credentialsId)
        assertEquals("bob", inserted.captured.username)
    }

    @Test
    fun `edit naming another server leaves a shared row untouched`() = runTest {
        shareSourceRow()
        val inserted = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.insert(capture(inserted)) } returns NEW_ROW_ID

        useCase(unsharedEdit.copy(host = OTHER_HOST))

        coVerify(exactly = 0) { credentialsRepository.update(any()) }
        assertEquals(OTHER_HOST, inserted.captured.server)
    }

    @Test
    fun `new password on the same account stays on the shared row`() = runTest {
        shareSourceRow()
        val updated = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.update(capture(updated)) } returns Unit

        val result = useCase(unsharedEdit.copy(password = "other"))

        assertEquals(SOURCE_ID, result.credentialsId)
        assertEquals("enc:other", updated.captured.encryptedPassword)
        coVerify(exactly = 0) { credentialsRepository.insert(any()) }
    }

    @Test
    fun `SMB user name in another case stays on the shared row`() = runTest {
        shareSourceRow()
        coEvery { credentialsRepository.getByCredentialId(SOURCE_ID) } returns smbRow

        val result = useCase(smbEdit.copy(username = "Alice"))

        assertEquals(SOURCE_ID, result.credentialsId)
        coVerify(exactly = 0) { credentialsRepository.insert(any()) }
    }

    @Test
    fun `edit naming another SMB share leaves a shared row untouched`() = runTest {
        shareSourceRow()
        coEvery { credentialsRepository.getByCredentialId(SOURCE_ID) } returns smbRow
        val inserted = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.insert(capture(inserted)) } returns NEW_ROW_ID

        useCase(smbEdit.copy(path = "backup/photos"))

        coVerify(exactly = 0) { credentialsRepository.update(any()) }
        assertEquals("backup", inserted.captured.shareName)
    }

    @Test
    fun `updateInPlace encrypts a legacy plaintext SSH key`() = runTest {
        val legacyPem = "-----" + "BEGIN OPENSSH PRIVATE KEY-----\nlegacy\n-----END OPENSSH PRIVATE KEY-----"
        coEvery { credentialsRepository.getByCredentialId(SOURCE_ID) } returns
            sourceRow.copy(sshPrivateKey = legacyPem)
        val updated = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.update(capture(updated)) } returns Unit

        useCase(unsharedEdit.copy(password = ""))

        assertEquals("enc:$legacyPem", updated.captured.sshPrivateKey)
    }

    @Test
    fun `copy encrypts a legacy plaintext SSH key`() = runTest {
        val legacyPem = "-----" + "BEGIN OPENSSH PRIVATE KEY-----\nlegacy\n-----END OPENSSH PRIVATE KEY-----"
        coEvery { credentialsRepository.getByCredentialId(SOURCE_ID) } returns
            sourceRow.copy(sshPrivateKey = legacyPem)
        val inserted = slot<NetworkCredentialsEntity>()
        coEvery { credentialsRepository.insert(capture(inserted)) } returns NEW_ROW_ID

        useCase(unchangedCopy)

        assertEquals("enc:$legacyPem", inserted.captured.sshPrivateKey)
    }

    private fun shareSourceRow() {
        coEvery { resourceRepository.getAllResourcesSync() } returns
            listOf(resourceOnSourceRow(EDITED_ID), resourceOnSourceRow(SIBLING_ID))
    }

    private fun resourceOnSourceRow(resourceId: Long) = MediaResource(
        id = resourceId,
        name = "resource-$resourceId",
        path = "sftp://$SOURCE_HOST:$SFTP_PORT/media",
        type = ResourceType.SFTP,
        credentialsId = SOURCE_ID
    )

    private companion object {
        const val SOURCE_ID = "source-credential"
        const val SOURCE_ROW_ID = 7L
        const val NEW_ROW_ID = 8L
        const val EDITED_ID = 1L
        const val SIBLING_ID = 2L
        const val SOURCE_HOST = "10.0.0.1"
        const val OTHER_HOST = "10.0.0.2"
        const val SFTP_PORT = 22
        const val SMB_PORT = 445
    }
}
