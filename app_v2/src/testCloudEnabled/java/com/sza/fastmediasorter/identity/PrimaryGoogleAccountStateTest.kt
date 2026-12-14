package com.sza.fastmediasorter.identity

import android.content.Context
import com.sza.fastmediasorter.core.util.GmsAvailabilityChecker
import com.sza.fastmediasorter.data.identity.transfer.TransferableSignInWriter
import com.sza.fastmediasorter.domain.identity.GoogleAccessToken
import com.sza.fastmediasorter.domain.identity.GoogleScope
import com.sza.fastmediasorter.domain.identity.GoogleTokenResult
import com.sza.fastmediasorter.domain.identity.IdentityFailureReason
import com.sza.fastmediasorter.domain.identity.IdentitySignInResult
import com.sza.fastmediasorter.domain.identity.NeedsResignInReason
import com.sza.fastmediasorter.domain.identity.PrimaryGoogleAccount
import com.sza.fastmediasorter.domain.identity.PrimaryGoogleAccountState
import com.sza.fastmediasorter.domain.identity.transfer.TransferableSignInProviderKeys
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * S0200 Step 02.5: covers the state-machine paths of [CredentialManagerGoogleIdentityRepository]
 * that don't require Credential Manager static-factory mocking. The interactive sign-in branches
 * (`signInPrimary`, `requestAdditionalScopes`, `requestSecondaryAccount`) live in the Robolectric
 * test in Step 02.6.
 *
 * Validated paths:
 *  - `getAccessToken` with `Unbound` state returns null and does not call the issuer.
 *  - `getAccessToken` with `Bound` state delegates to issuer and returns its token.
 *  - `getAccessToken` returning null transitions state to `NeedsResignIn(TokenExpired)`.
 *  - `signOutPrimary` clears issuer + store and emits `Unbound`.
 *  - `invalidateToken` delegates to issuer.
 *  - A call made before the asynchronous restore lands waits for it (S3754).
 *  - An uncommitted store write publishes no binding (S3754).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrimaryGoogleAccountStateTest {

    private val context: Context = mockk(relaxed = true)
    private lateinit var store: PrimaryGoogleAccountStore
    private lateinit var issuer: GoogleTokenIssuer
    private lateinit var transferWriter: TransferableSignInWriter
    private lateinit var authorizer: GoogleScopeAuthorizer
    private lateinit var repo: CredentialManagerGoogleIdentityRepository

    private val scopes = setOf(GoogleScope.DRIVE, GoogleScope.DRIVE_READONLY)

    private val sampleAccount = PrimaryGoogleAccount(
        email = "user@example.com",
        displayName = "Test User",
        photoUrl = null,
        grantedScopes = scopes,
        boundAt = Instant.parse("2026-05-16T20:00:00Z")
    )

    @Before
    fun setUp() {
        store = mockk(relaxed = true)
        issuer = mockk(relaxed = true)
        transferWriter = mockk(relaxed = true)
        authorizer = mockk(relaxed = true)
        coEvery { store.save(any()) } returns true
    }

    private fun TestScope.buildRepo(): CredentialManagerGoogleIdentityRepository =
        CredentialManagerGoogleIdentityRepository(
            appContext = context,
            store = store,
            tokenIssuer = issuer,
            scope = this,
            webClientId = "stub-web-client-id",
            transferableSignInWriter = transferWriter,
            scopeAuthorizer = authorizer
        )

    @Test
    fun `getAccessToken when Unbound returns null and does not call issuer`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns null
        repo = buildRepo()

        val token = repo.getAccessToken(scopes)

        assertNull(token)
        coVerify(exactly = 0) { issuer.issue(any(), any()) }
        assertTrue(repo.state.value is PrimaryGoogleAccountState.Unbound)
    }

    @Test
    fun `getAccessToken when Bound returns issuer token`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        val expectedToken = GoogleAccessToken(
            token = "secret-access-token",
            scopes = scopes,
            expiresAt = Instant.parse("2026-05-16T21:00:00Z")
        )
        coEvery { issuer.issue(sampleAccount.email, scopes) } returns TokenIssueResult.Success(expectedToken)
        repo = buildRepo()

        val token = repo.getAccessToken(scopes)

        assertNotNull(token)
        assertEquals(expectedToken.token, token!!.token)
        assertTrue(repo.state.value is PrimaryGoogleAccountState.Bound)
    }

    @Test
    fun `getAccessToken on Failed flips state to NeedsResignIn`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        coEvery { issuer.issue(sampleAccount.email, scopes) } returns TokenIssueResult.Failed
        repo = buildRepo()

        val token = repo.getAccessToken(scopes)

        assertNull(token)
        val state = repo.state.value
        assertTrue("expected NeedsResignIn, got $state", state is PrimaryGoogleAccountState.NeedsResignIn)
        assertEquals(
            NeedsResignInReason.TokenExpired,
            (state as PrimaryGoogleAccountState.NeedsResignIn).reason
        )
    }

    @Test
    fun `getAccessToken on AccountAbsent clears binding and emits Unbound`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        coEvery { issuer.issue(sampleAccount.email, scopes) } returns TokenIssueResult.AccountAbsent
        repo = buildRepo()

        val token = repo.getAccessToken(scopes)

        assertNull(token)
        coVerify(exactly = 1) { store.clear() }
        assertTrue(repo.state.value is PrimaryGoogleAccountState.Unbound)
    }

    @Test
    fun `signOutPrimary clears issuer and store and emits Unbound`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        repo = buildRepo()

        repo.signOutPrimary()

        coVerify(exactly = 1) { issuer.invalidate() }
        coVerify(exactly = 1) { store.clear() }
        assertTrue(repo.state.value is PrimaryGoogleAccountState.Unbound)
    }

    @Test
    fun `invalidateToken delegates to issuer`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns null
        repo = buildRepo()

        repo.invalidateToken()

        coVerify(exactly = 1) { issuer.invalidate() }
    }

    // region - S4427 consent required

    @Test
    fun `consent for a never granted scope keeps Bound and names the scope`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        val appData = setOf(GoogleScope.DRIVE_APPDATA)
        coEvery { issuer.issue(sampleAccount.email, appData) } returns TokenIssueResult.ConsentRequired
        repo = buildRepo()

        val result = repo.issueAccessToken(appData)

        assertEquals(GoogleTokenResult.ConsentRequired(appData), result)
        assertTrue(repo.state.value is PrimaryGoogleAccountState.Bound)
        assertNull(repo.getAccessToken(appData))
        assertTrue(repo.state.value is PrimaryGoogleAccountState.Bound)
    }

    @Test
    fun `consent for an already granted scope means revoked and asks for re-sign-in`() =
        runTest(UnconfinedTestDispatcher()) {
            coEvery { store.load() } returns sampleAccount
            coEvery { issuer.issue(sampleAccount.email, scopes) } returns TokenIssueResult.ConsentRequired
            repo = buildRepo()

            val result = repo.issueAccessToken(scopes)

            assertEquals(GoogleTokenResult.Unavailable, result)
            val state = repo.state.value
            assertTrue("expected NeedsResignIn, got $state", state is PrimaryGoogleAccountState.NeedsResignIn)
            assertEquals(
                NeedsResignInReason.ScopeRevoked,
                (state as PrimaryGoogleAccountState.NeedsResignIn).reason
            )
        }

    @Test
    fun `grantScopes adds the granted scope to the binding`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        val appData = setOf(GoogleScope.DRIVE_APPDATA)
        coEvery { authorizer.authorize(context, sampleAccount.email, appData) } returns
            ScopeAuthorization.Granted(appData)
        val saved = slot<PrimaryGoogleAccount>()
        coEvery { store.save(capture(saved)) } returns true
        repo = buildRepo()

        val result = repo.grantScopes(context, appData)

        assertTrue(result is IdentitySignInResult.Success)
        assertEquals(scopes + appData, saved.captured.grantedScopes)
        val bound = repo.state.value as PrimaryGoogleAccountState.Bound
        assertEquals(scopes + appData, bound.account.grantedScopes)
        coVerify(exactly = 1) { issuer.forgetConsentRefusals() }
    }

    @Test
    fun `grantScopes declined leaves the binding unchanged`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        coEvery { authorizer.authorize(any(), any(), any()) } returns ScopeAuthorization.Cancelled
        repo = buildRepo()

        val result = repo.grantScopes(context, setOf(GoogleScope.DRIVE_APPDATA))

        assertEquals(IdentitySignInResult.Cancelled, result)
        coVerify(exactly = 0) { issuer.forgetConsentRefusals() }
        coVerify(exactly = 0) { store.save(any()) }
        assertEquals(sampleAccount, (repo.state.value as PrimaryGoogleAccountState.Bound).account)
    }

    @Test
    fun `grantScopes without a bound account fails`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns null
        repo = buildRepo()

        val result = repo.grantScopes(context, setOf(GoogleScope.DRIVE_APPDATA))

        assertEquals(IdentitySignInResult.Failed(IdentityFailureReason.UnknownError), result)
        coVerify(exactly = 0) { authorizer.authorize(any(), any(), any()) }
    }

    // endregion

    // region - S2101 transferable sign-in
    @Test
    fun `signOutPrimary removes the transferable envelope`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        repo = buildRepo()

        repo.signOutPrimary()

        coVerify(exactly = 1) { transferWriter.removeEntry(TransferableSignInProviderKeys.GOOGLE_PRIMARY) }
    }

    @Test
    fun `stale binding self-heal removes the transferable envelope`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        coEvery { issuer.issue(any(), any()) } returns TokenIssueResult.AccountAbsent
        repo = buildRepo()

        repo.getAccessToken(scopes)

        coVerify(exactly = 1) { transferWriter.removeEntry(TransferableSignInProviderKeys.GOOGLE_PRIMARY) }
    }

    @Test
    fun `restoreTransferredBinding binds the account and writes no token`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns null
        repo = buildRepo()

        val restored = repo.restoreTransferredBinding("migrated@example.com", scopes)

        assertTrue(restored)
        val bound = repo.state.value as PrimaryGoogleAccountState.Bound
        assertEquals("migrated@example.com", bound.account.email)
        assertEquals(scopes, bound.account.grantedScopes)
        coVerify(exactly = 1) { store.save(any()) }
        // ADR-2 held mechanically: restoring must not mint or persist a token, only the binding.
        coVerify(exactly = 0) { issuer.issue(any(), any()) }
    }

    @Test
    fun `restoreTransferredBinding refuses to displace an existing binding`() = runTest(UnconfinedTestDispatcher()) {
        coEvery { store.load() } returns sampleAccount
        repo = buildRepo()

        val restored = repo.restoreTransferredBinding("someone-else@example.com", scopes)

        assertTrue(!restored)
        val bound = repo.state.value as PrimaryGoogleAccountState.Bound
        assertEquals(sampleAccount.email, bound.account.email)
    }

    @Test
    fun `restoreTransferredBinding does not publish a binding the store failed to write`() =
        runTest(UnconfinedTestDispatcher()) {
            coEvery { store.load() } returns null
            coEvery { store.save(any()) } returns false
            repo = buildRepo()

            val restored = repo.restoreTransferredBinding("migrated@example.com", scopes)

            assertFalse(restored)
            assertEquals(PrimaryGoogleAccountState.Unbound, repo.state.value)
        }

    @Test
    fun `getAccessToken made before the restore lands waits for the stored binding`() =
        runTest(UnconfinedTestDispatcher()) {
            coEvery { store.load() } coAnswers {
                delay(RESTORE_DELAY_MS)
                sampleAccount
            }
            val expectedToken = GoogleAccessToken(
                token = "late-restore-token",
                scopes = scopes,
                expiresAt = Instant.parse("2026-05-16T21:00:00Z")
            )
            coEvery { issuer.issue(sampleAccount.email, scopes) } returns TokenIssueResult.Success(expectedToken)
            repo = buildRepo()

            val token = repo.getAccessToken(scopes)

            assertEquals(expectedToken.token, token?.token)
        }

    @Test
    fun `signInPrimary uses recheckFor return value even when cached GMS status stays OK`() =
        runTest(UnconfinedTestDispatcher()) {
            coEvery { store.load() } returns null
            repo = buildRepo()
            mockkObject(GmsAvailabilityChecker)
            try {
                GmsAvailabilityChecker.resetStatusForTest()
                every {
                    GmsAvailabilityChecker.recheckFor(
                        any(),
                        GmsAvailabilityChecker.MIN_GMS_VERSION_FOR_CREDENTIAL_MANAGER
                    )
                } returns GmsAvailabilityChecker.Status.UNAVAILABLE

                val result = repo.signInPrimary(context, scopes)

                assertEquals(IdentitySignInResult.Failed(IdentityFailureReason.PlayServicesUnavailable), result)
                assertEquals(
                    PrimaryGoogleAccountState.Error(IdentityFailureReason.PlayServicesUnavailable),
                    repo.state.value
                )
            } finally {
                unmockkObject(GmsAvailabilityChecker)
                GmsAvailabilityChecker.resetStatusForTest()
            }
        }

    // endregion

    private companion object {
        const val RESTORE_DELAY_MS = 100L
    }
}
