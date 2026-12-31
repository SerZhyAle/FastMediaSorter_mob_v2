package com.sza.fastmediasorter.data.cloud

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** [CloudAccountClients]: one client per account, auth-required instead of a fallback to another account. */
class CloudAccountClientsTest {

    private val googleDefault: GoogleDriveRestClient = mockk(relaxed = true)
    private val dropboxDefault: DropboxClient = mockk(relaxed = true)
    private val oneDriveDefault: OneDriveRestClient = mockk(relaxed = true)
    private val created = mutableListOf<DropboxClient>()
    private val createdGoogle = mutableMapOf<String, GoogleDriveRestClient>()
    private val createdOneDrive = mutableMapOf<String, OneDriveRestClient>()
    private var factoryAnswersNull = false
    private var googleRestoreAnswer = true
    private var oneDriveRestoreAnswer = true

    private val factory = object : CloudAccountClientFactory {
        override fun createDropbox(): DropboxClient? {
            if (factoryAnswersNull) return null
            val client: DropboxClient = mockk(relaxed = true)
            every { client.isAuthenticated() } returns true
            coEvery { client.tryRestoreForAccount(any()) } returns true
            created += client
            return client
        }

        override fun createGoogleDrive(boundAccount: String): GoogleDriveRestClient? {
            if (factoryAnswersNull) return null
            val client: GoogleDriveRestClient = mockk(relaxed = true)
            every { client.isAuthenticated() } returns true
            coEvery { client.tryRestoreForAccount(boundAccount) } returns googleRestoreAnswer
            createdGoogle[boundAccount] = client
            return client
        }

        override fun createOneDrive(boundAccount: String): OneDriveRestClient? {
            if (factoryAnswersNull) return null
            val client: OneDriveRestClient = mockk(relaxed = true)
            every { client.isAuthenticated() } returns true
            every { client.getAccountEmail() } returns boundAccount
            // The real client compares the e-mail ignoring case, as OneDriveAuthCoordinator does.
            coEvery {
                client.tryRestoreForAccount(match { it.equals(boundAccount, ignoreCase = true) })
            } returns oneDriveRestoreAnswer
            createdOneDrive[boundAccount] = client
            return client
        }
    }

    private lateinit var registry: CloudAccountClients

    @Before
    fun setUp() {
        registry = CloudAccountClients(googleDefault, dropboxDefault, oneDriveDefault, factory)
    }

    private suspend fun readyClient(provider: CloudProvider, key: String): CloudStorageClient =
        (registry.acquire(provider, key) as CloudAccountClient.Ready).client

    @Test
    fun `two dropbox keys give two different clients and a repeated key gives the same one`() = runTest {
        val first = (registry.acquire(CloudProvider.DROPBOX, "dbid:ONE") as CloudAccountClient.Ready).client
        val second = (registry.acquire(CloudProvider.DROPBOX, "dbid:TWO") as CloudAccountClient.Ready).client
        val again = (registry.acquire(CloudProvider.DROPBOX, "dbid:ONE") as CloudAccountClient.Ready).client

        assertNotSame(first, second)
        assertSame(first, again)
        assertEquals(2, created.size)
    }

    @Test
    fun `failed restore answers auth required and the next acquire starts a fresh client`() = runTest {
        val first = (registry.acquire(CloudProvider.DROPBOX, "dbid:ONE") as CloudAccountClient.Ready).client
        coEvery { (first as DropboxClient).tryRestoreForAccount("dbid:ONE") } returns false

        val result = registry.acquire(CloudProvider.DROPBOX, "dbid:ONE")

        assertEquals(CloudAccountClient.AuthRequired(CloudProvider.DROPBOX, "dbid:ONE"), result)
        val next = (registry.acquire(CloudProvider.DROPBOX, "dbid:ONE") as CloudAccountClient.Ready).client
        assertNotSame(first, next)
    }

    @Test
    fun `peek is null before acquire and the same client after it`() = runTest {
        assertNull(registry.peek(CloudProvider.DROPBOX, "dbid:ONE"))

        val acquired = (registry.acquire(CloudProvider.DROPBOX, "dbid:ONE") as CloudAccountClient.Ready).client

        assertSame(acquired, registry.peek(CloudProvider.DROPBOX, "dbid:ONE"))
        assertNull(registry.peek(CloudProvider.DROPBOX, "dbid:TWO"))
    }

    @Test
    fun `release makes peek null again`() = runTest {
        registry.acquire(CloudProvider.DROPBOX, "dbid:ONE")

        registry.release(CloudProvider.DROPBOX, "dbid:ONE")

        assertNull(registry.peek(CloudProvider.DROPBOX, "dbid:ONE"))
    }

    @Test
    fun `blank key addresses the default client and restores it from storage`() = runTest {
        every { dropboxDefault.isAuthenticated() } returns false
        coEvery { dropboxDefault.tryRestoreFromStorage() } returns true

        val result = registry.acquire(CloudProvider.DROPBOX, "  ")

        assertSame(dropboxDefault, (result as CloudAccountClient.Ready).client)
        assertTrue(created.isEmpty())
    }

    @Test
    fun `default client that cannot restore answers auth required without an account`() = runTest {
        every { oneDriveDefault.isAuthenticated() } returns false
        coEvery { oneDriveDefault.tryRestoreFromStorage() } returns false

        val result = registry.acquire(CloudProvider.ONEDRIVE, null)

        assertEquals(CloudAccountClient.AuthRequired(CloudProvider.ONEDRIVE, null), result)
    }

    @Test
    fun `factory without an sdk answers auth required for a keyed dropbox request`() = runTest {
        factoryAnswersNull = true

        val result = registry.acquire(CloudProvider.DROPBOX, "dbid:ONE")

        assertEquals(CloudAccountClient.AuthRequired(CloudProvider.DROPBOX, "dbid:ONE"), result)
    }

    @Test
    fun `two google e-mails give two different clients and the e-mail case does not matter`() = runTest {
        val first = readyClient(CloudProvider.GOOGLE_DRIVE, "one@example.com")
        val second = readyClient(CloudProvider.GOOGLE_DRIVE, "two@example.com")
        val again = readyClient(CloudProvider.GOOGLE_DRIVE, "one@example.com")

        assertNotSame(first, second)
        assertSame(first, again)
        assertEquals(setOf("one@example.com", "two@example.com"), createdGoogle.keys)
        assertSame(first, registry.peek(CloudProvider.GOOGLE_DRIVE, "ONE@Example.com"))
    }

    @Test
    fun `google client that cannot restore its account answers auth required`() = runTest {
        googleRestoreAnswer = false

        val result = registry.acquire(CloudProvider.GOOGLE_DRIVE, "one@example.com")

        assertEquals(CloudAccountClient.AuthRequired(CloudProvider.GOOGLE_DRIVE, "one@example.com"), result)
        assertNull(registry.peek(CloudProvider.GOOGLE_DRIVE, "one@example.com"))
    }

    @Test
    fun `two onedrive e-mails give two different clients and the e-mail case does not matter`() = runTest {
        val first = readyClient(CloudProvider.ONEDRIVE, "one@outlook.com")
        val second = readyClient(CloudProvider.ONEDRIVE, "two@outlook.com")
        val again = readyClient(CloudProvider.ONEDRIVE, "ONE@Outlook.com")

        assertNotSame(first, second)
        assertSame(first, again)
        assertEquals(setOf("one@outlook.com", "two@outlook.com"), createdOneDrive.keys)
        assertSame(first, registry.peek(CloudProvider.ONEDRIVE, "ONE@example.com".replace("example", "outlook")))
        assertSame(second, registry.peek(CloudProvider.ONEDRIVE, "two@outlook.com"))
    }

    @Test
    fun `onedrive client that cannot restore answers auth required and evicts the entry`() = runTest {
        oneDriveRestoreAnswer = false

        val result = registry.acquire(CloudProvider.ONEDRIVE, "one@outlook.com")

        assertEquals(CloudAccountClient.AuthRequired(CloudProvider.ONEDRIVE, "one@outlook.com"), result)
        assertNull(registry.peek(CloudProvider.ONEDRIVE, "one@outlook.com"))
    }

    @Test
    fun `onedrive factory without an sdk answers auth required for a keyed request`() = runTest {
        factoryAnswersNull = true

        val result = registry.acquire(CloudProvider.ONEDRIVE, "one@outlook.com")

        assertEquals(CloudAccountClient.AuthRequired(CloudProvider.ONEDRIVE, "one@outlook.com"), result)
    }

    @Test
    fun `onedrive release forgets only that account`() = runTest {
        registry.acquire(CloudProvider.ONEDRIVE, "one@outlook.com")
        registry.acquire(CloudProvider.ONEDRIVE, "two@outlook.com")

        registry.release(CloudProvider.ONEDRIVE, "ONE@outlook.com")

        assertNull(registry.peek(CloudProvider.ONEDRIVE, "one@outlook.com"))
        assertTrue(registry.peek(CloudProvider.ONEDRIVE, "two@outlook.com") != null)
    }

    @Test
    fun `google release forgets only that account`() = runTest {
        registry.acquire(CloudProvider.GOOGLE_DRIVE, "one@example.com")
        registry.acquire(CloudProvider.GOOGLE_DRIVE, "two@example.com")

        registry.release(CloudProvider.GOOGLE_DRIVE, "ONE@example.com")

        assertNull(registry.peek(CloudProvider.GOOGLE_DRIVE, "one@example.com"))
        assertTrue(registry.peek(CloudProvider.GOOGLE_DRIVE, "two@example.com") != null)
    }
}
