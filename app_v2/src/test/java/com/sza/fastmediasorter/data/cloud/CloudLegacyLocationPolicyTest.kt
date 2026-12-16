package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [CloudLegacyLocationPolicy]: the account-less fallback exists only where no account can be mistaken for another. */
class CloudLegacyLocationPolicyTest {

    private val repository = mockk<NetworkCredentialsRepository>()
    private val policy = CloudLegacyLocationPolicy(repository)

    private fun account(type: CloudProvider, id: String): NetworkCredentialsEntity = mockk {
        every { this@mockk.type } returns type.name
        every { accountId } returns id
    }

    private fun stored(vararg accounts: NetworkCredentialsEntity) {
        every { repository.getAllCredentials() } returns flowOf(accounts.toList())
    }

    @Test
    fun `one stored account of the provider allows the account-less form`() = runTest {
        stored(account(CloudProvider.DROPBOX, "dbid:ONE"))

        assertEquals(
            "cloud://dropbox/Photos/a.jpg",
            policy.legacyFormOf("cloud://dropbox~dbid%3AONE/Photos/a.jpg")
        )
    }

    @Test
    fun `no stored account allows the account-less form`() = runTest {
        stored()

        assertEquals(
            "cloud://onedrive/ITEM",
            policy.legacyFormOf("cloud://onedrive~me%40example.com/ITEM")
        )
    }

    @Test
    fun `two stored accounts of the provider refuse the account-less form`() = runTest {
        stored(account(CloudProvider.DROPBOX, "dbid:ONE"), account(CloudProvider.DROPBOX, "dbid:TWO"))

        assertNull(policy.legacyFormOf("cloud://dropbox~dbid%3AONE/Photos/a.jpg"))
    }

    @Test
    fun `accounts of another provider do not count`() = runTest {
        stored(
            account(CloudProvider.DROPBOX, "dbid:ONE"),
            account(CloudProvider.GOOGLE_DRIVE, "a@example.com"),
            account(CloudProvider.GOOGLE_DRIVE, "b@example.com")
        )

        assertEquals(
            "cloud://dropbox/x",
            policy.legacyFormOf("cloud://dropbox~dbid%3AONE/x")
        )
    }

    @Test
    fun `an account-less or non-cloud string has no legacy form`() = runTest {
        stored(account(CloudProvider.DROPBOX, "dbid:ONE"))

        assertNull(policy.legacyFormOf("cloud://dropbox/Photos/a.jpg"))
        assertNull(policy.legacyFormOf("/storage/emulated/0/a.jpg"))
    }
}
