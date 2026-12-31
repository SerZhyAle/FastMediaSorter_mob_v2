package com.sza.fastmediasorter.data.cloud

import android.app.Activity
import android.content.Context
import com.microsoft.identity.client.IAccount
import com.microsoft.identity.client.IAuthenticationResult
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

/**
 * FMSAND-5680: tests multi-account MSAL coordinator isolation, generation invalidation,
 * non-destructive interactive sign-in, isolated sign-out, and single-account upgrade discovery.
 */
@OptIn(ExperimentalCoroutinesApi::class)
// Robolectric supplies the real org.json the account serialization is built on.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OneDriveAuthCoordinatorTest {

    private class FakeMsalSessionStore : OneDriveMsalSessionStore {
        val accounts = mutableListOf<IAccount>()
        val silentTokens = mutableMapOf<String, IAuthenticationResult?>()
        val generations = ConcurrentHashMap<String, Long>()
        val removedEmails = mutableListOf<String>()
        var nextInteractiveOutcome: OneDriveInteractiveOutcome? = null

        override suspend fun ensureInitialized(): Boolean = true

        override suspend fun loadAccounts(): List<IAccount> = accounts.toList()

        override suspend fun findAccount(email: String): IAccount? =
            accounts.firstOrNull { it.username.equals(email, ignoreCase = true) }

        override suspend fun listAccountEmails(): List<String> =
            accounts.mapNotNull { it.username.takeIf(String::isNotBlank) }.distinctBy { it.lowercase() }

        override suspend fun acquireTokenSilently(
            account: IAccount,
            scopes: Array<String>,
            forceRefresh: Boolean
        ): IAuthenticationResult? = silentTokens[account.username.lowercase()]

        override fun acquireTokenInteractive(
            activity: Activity,
            scopes: Array<String>,
            loginHint: String?,
            callback: (OneDriveInteractiveOutcome) -> Unit
        ) {
            val outcome = nextInteractiveOutcome ?: OneDriveInteractiveOutcome.Cancelled
            if (outcome is OneDriveInteractiveOutcome.Success) {
                val acc = outcome.result.account
                if (accounts.none { it.username.equals(acc.username, ignoreCase = true) }) {
                    accounts += acc
                }
                bumpGeneration(acc.username)
            }
            callback(outcome)
        }

        override suspend fun removeAccount(account: IAccount): Boolean {
            removedEmails += account.username
            accounts.removeAll { it.username.equals(account.username, ignoreCase = true) }
            bumpGeneration(account.username)
            return true
        }

        override fun generationFor(email: String): Long = generations[email.lowercase()] ?: 0L

        override fun bumpGeneration(email: String) {
            val key = email.lowercase()
            generations[key] = (generations[key] ?: 0L) + 1L
        }
    }

    private val context: Context = mockk(relaxed = true)
    private val insertedEntities = mutableListOf<NetworkCredentialsEntity>()
    private val credsRepo: NetworkCredentialsRepository = mockk(relaxed = true) {
        coEvery { getByTypeAndAccountId(any(), any()) } answers {
            val type = firstArg<String>()
            val accountId = secondArg<String>()
            insertedEntities.firstOrNull { it.type == type && it.accountId.equals(accountId, ignoreCase = true) }
        }
        coEvery { insert(any()) } answers {
            insertedEntities += firstArg<NetworkCredentialsEntity>()
            0L
        }
    }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    // signIn hops to Dispatchers.Main; on the plain JVM its Handler.post is a stub that never runs the block.
    @Before
    fun setMainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }
    private val store = FakeMsalSessionStore()

    private fun mockAccount(email: String, id: String = "id-$email"): IAccount = mockk {
        every { username } returns email
        every { getId() } returns id
        every { authority } returns "https://login.microsoftonline.com/common"
    }

    private fun mockAuthResult(account: IAccount, token: String): IAuthenticationResult = mockk {
        every { getAccount() } returns account
        every { accessToken } returns token
    }

    @Test
    fun `two bound coordinators share one store and hold distinct tokens concurrently`() = runTest {
        val accA = mockAccount("alpha@outlook.com")
        val accB = mockAccount("beta@outlook.com")
        store.accounts += listOf(accA, accB)
        store.silentTokens["alpha@outlook.com"] = mockAuthResult(accA, "token-alpha")
        store.silentTokens["beta@outlook.com"] = mockAuthResult(accB, "token-beta")

        val coordA = OneDriveAuthCoordinator(context, credsRepo, appScope, store, boundAccount = "alpha@outlook.com")
        val coordB = OneDriveAuthCoordinator(context, credsRepo, appScope, store, boundAccount = "beta@outlook.com")

        assertTrue(coordA.tryRestoreForAccount("alpha@outlook.com"))
        assertTrue(coordB.tryRestoreForAccount("beta@outlook.com"))

        assertEquals("token-alpha", coordA.accessToken)
        assertEquals("token-beta", coordB.accessToken)
        assertEquals("alpha@outlook.com", coordA.accountEmail)
        assertEquals("beta@outlook.com", coordB.accountEmail)
    }

    @Test
    fun `bound coordinator fails closed for another account email`() = runTest {
        val accA = mockAccount("alpha@outlook.com")
        val accB = mockAccount("beta@outlook.com")
        store.accounts += listOf(accA, accB)
        store.silentTokens["alpha@outlook.com"] = mockAuthResult(accA, "token-alpha")
        store.silentTokens["beta@outlook.com"] = mockAuthResult(accB, "token-beta")

        val coordA = OneDriveAuthCoordinator(context, credsRepo, appScope, store, boundAccount = "alpha@outlook.com")

        assertFalse(coordA.tryRestoreForAccount("beta@outlook.com"))
        assertNull(coordA.accessToken)
    }

    @Test
    fun `signOutLocal removes only target account and leaves other cached account live`() = runTest {
        val accA = mockAccount("alpha@outlook.com")
        val accB = mockAccount("beta@outlook.com")
        store.accounts += listOf(accA, accB)
        store.silentTokens["alpha@outlook.com"] = mockAuthResult(accA, "token-alpha")
        store.silentTokens["beta@outlook.com"] = mockAuthResult(accB, "token-beta")

        val coordA = OneDriveAuthCoordinator(context, credsRepo, appScope, store, boundAccount = "alpha@outlook.com")
        val coordB = OneDriveAuthCoordinator(context, credsRepo, appScope, store, boundAccount = "beta@outlook.com")
        assertTrue(coordA.tryRestoreForAccount("alpha@outlook.com"))
        assertTrue(coordB.tryRestoreForAccount("beta@outlook.com"))

        coordA.signOutLocal {}

        assertEquals(listOf("alpha@outlook.com"), store.removedEmails)
        assertFalse(coordA.isAuthenticated())
        assertTrue(coordB.isAuthenticated())
        assertEquals("token-beta", coordB.accessToken)
    }

    @Test
    fun `interactive signIn adds second account without removing first`() = runTest {
        val accA = mockAccount("alpha@outlook.com")
        val accB = mockAccount("beta@outlook.com")
        store.accounts += accA
        store.silentTokens["alpha@outlook.com"] = mockAuthResult(accA, "token-alpha")
        store.nextInteractiveOutcome = OneDriveInteractiveOutcome.Success(mockAuthResult(accB, "token-beta"))

        val defaultCoord = OneDriveAuthCoordinator(context, credsRepo, appScope, store, boundAccount = null)
        val resultDeferred = CompletableDeferred<AuthResult>()
        defaultCoord.signIn(mockk(relaxed = true)) { resultDeferred.complete(it) }
        val result = resultDeferred.await()

        assertTrue(result is AuthResult.Success)
        assertEquals("beta@outlook.com", (result as AuthResult.Success).accountName)
        assertTrue(store.removedEmails.isEmpty())
        assertEquals(listOf("alpha@outlook.com", "beta@outlook.com"), store.listAccountEmails())
        assertTrue(insertedEntities.any { it.accountId == "beta@outlook.com" })
    }

    @Test
    fun `default coordinator discovers legacy cached account on upgrade and registers it in DB`() = runTest {
        val legacyAcc = mockAccount("legacy@outlook.com")
        store.accounts += legacyAcc
        store.silentTokens["legacy@outlook.com"] = mockAuthResult(legacyAcc, "token-legacy")

        val defaultCoord = OneDriveAuthCoordinator(context, credsRepo, appScope, store, boundAccount = null)

        val listed = defaultCoord.listCachedAccounts()
        assertEquals(listOf("legacy@outlook.com"), listed)
        assertTrue(insertedEntities.any { it.accountId == "legacy@outlook.com" })
        assertTrue(defaultCoord.tryRestoreFromStorage())
        assertEquals("token-legacy", defaultCoord.accessToken)
    }
}
