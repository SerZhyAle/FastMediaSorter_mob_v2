package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.testing.createMediaResource
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [CloudOwnerAccountResolver]: who owns an account-less cloud location, and when nobody can be named. */
class CloudOwnerAccountResolverTest {

    private val repository = mockk<ResourceRepository>()
    private val resolver = CloudOwnerAccountResolver(repository)

    private fun cloud(
        id: Long,
        provider: CloudProvider,
        account: String?,
        folder: String? = null
    ): MediaResource = createMediaResource(
        id = id,
        path = "cloud://${provider.name.lowercase()}/${folder.orEmpty()}",
        type = ResourceType.CLOUD,
        credentialsId = account,
        cloudProvider = provider,
        cloudFolderId = folder
    )

    private fun stored(vararg resources: MediaResource) {
        coEvery { repository.getAllResourcesSync() } returns resources.toList()
    }

    @Test
    fun `no cloud resource of the provider means the default account`() = runTest {
        stored(createMediaResource(id = 1L))

        assertEquals(OwnerAccount.None, resolver.accountFor(CloudProvider.DROPBOX, "Photos/a.jpg"))
    }

    @Test
    fun `one account owns every location of the provider`() = runTest {
        stored(cloud(1L, CloudProvider.GOOGLE_DRIVE, "one@example.com"))

        assertEquals(
            OwnerAccount.Account("one@example.com"),
            resolver.accountFor(CloudProvider.GOOGLE_DRIVE, "someFileId")
        )
    }

    @Test
    fun `two resources of one account still name one owner`() = runTest {
        stored(
            cloud(1L, CloudProvider.DROPBOX, "dbid:ONE", "/Photos"),
            cloud(2L, CloudProvider.DROPBOX, "DBID:ONE", "/Videos")
        )

        assertEquals(OwnerAccount.Account("dbid:ONE"), resolver.accountFor(CloudProvider.DROPBOX, "Misc/a.jpg"))
    }

    @Test
    fun `a dropbox folder prefix narrows two accounts to one`() = runTest {
        stored(
            cloud(1L, CloudProvider.DROPBOX, "dbid:ONE", "/Photos"),
            cloud(2L, CloudProvider.DROPBOX, "dbid:TWO", "/Work")
        )

        assertEquals(
            OwnerAccount.Account("dbid:TWO"),
            resolver.accountFor(CloudProvider.DROPBOX, "Work/2026/report.pdf")
        )
    }

    @Test
    fun `equal dropbox folders in two accounts are ambiguous`() = runTest {
        stored(
            cloud(1L, CloudProvider.DROPBOX, "dbid:ONE", "/Photos"),
            cloud(2L, CloudProvider.DROPBOX, "dbid:TWO", "/Photos")
        )

        assertEquals(OwnerAccount.Ambiguous, resolver.accountFor(CloudProvider.DROPBOX, "Photos/a.jpg"))
    }

    @Test
    fun `two google accounts are ambiguous because a file id carries no folder`() = runTest {
        stored(
            cloud(1L, CloudProvider.GOOGLE_DRIVE, "one@example.com", "folderA"),
            cloud(2L, CloudProvider.GOOGLE_DRIVE, "two@example.com", "folderB")
        )

        assertEquals(OwnerAccount.Ambiguous, resolver.accountFor(CloudProvider.GOOGLE_DRIVE, "fileId"))
    }

    @Test
    fun `resources of another provider do not count`() = runTest {
        stored(
            cloud(1L, CloudProvider.ONEDRIVE, "one@example.com"),
            cloud(2L, CloudProvider.GOOGLE_DRIVE, "two@example.com")
        )

        assertEquals(OwnerAccount.Account("two@example.com"), resolver.accountFor(CloudProvider.GOOGLE_DRIVE, "x"))
    }

    @Test
    fun `isSameAccountAs is true for equal accounts and for two defaults only`() {
        assertTrue(OwnerAccount.Account("A@x.com").isSameAccountAs(OwnerAccount.Account("a@x.com")))
        assertTrue(OwnerAccount.None.isSameAccountAs(OwnerAccount.None))
        assertFalse(OwnerAccount.Account("a@x.com").isSameAccountAs(OwnerAccount.Account("b@x.com")))
        assertFalse(OwnerAccount.Account("a@x.com").isSameAccountAs(OwnerAccount.None))
        assertFalse(OwnerAccount.Ambiguous.isSameAccountAs(OwnerAccount.Ambiguous))
    }
}
