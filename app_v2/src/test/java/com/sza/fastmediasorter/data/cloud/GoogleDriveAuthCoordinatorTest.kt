package com.sza.fastmediasorter.data.cloud

import android.content.Context
import android.util.Log
import com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveHttpClient
import com.sza.fastmediasorter.domain.identity.GoogleAccessToken
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import com.sza.fastmediasorter.domain.identity.GoogleScope
import com.sza.fastmediasorter.domain.identity.PrimaryGoogleAccount
import com.sza.fastmediasorter.domain.identity.PrimaryGoogleAccountState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import timber.log.Timber
import java.time.Instant

class GoogleDriveAuthCoordinatorTest {

    private val context = mockk<Context>(relaxed = true)
    private val httpClient = mockk<GoogleDriveHttpClient>(relaxed = true)

    private fun fakeScopePolicy(
        apiScopes: Set<GoogleScope> = setOf(GoogleScope.DRIVE_FILE),
    ): GoogleDriveScopePolicy = object : GoogleDriveScopePolicy {
        override val signInScopes: Set<GoogleScope> = apiScopes + GoogleScope.EMAIL
        override val driveApiScopes: Set<GoogleScope> = apiScopes
        override val thumbnailScopes: Set<GoogleScope> = apiScopes
        override val driveConsentGrantScopes: Set<GoogleScope> = apiScopes
        override val requiredDriveConsentScopes: Set<GoogleScope> = apiScopes
        override val supportsArbitraryFolderBrowse: Boolean = GoogleScope.DRIVE in apiScopes
    }

    private fun buildCoordinator(
        stateFlow: MutableStateFlow<PrimaryGoogleAccountState>,
        browserAuth: GoogleDriveBrowserAuthManager = unsignedBrowserAuth(),
        nowMs: () -> Long = { INITIAL_NOW_MS },
        identity: GoogleIdentityRepository = mockk<GoogleIdentityRepository>(relaxed = true) {
            every { state } returns stateFlow
        },
        scopePolicy: GoogleDriveScopePolicy = fakeScopePolicy(),
        boundAccount: String? = null,
    ): Pair<GoogleDriveAuthCoordinator, GoogleIdentityRepository> =
        GoogleDriveAuthCoordinator(
            context = context,
            httpClient = httpClient,
            identityRepository = identity,
            browserAuthManager = browserAuth,
            scopePolicy = scopePolicy,
            boundAccount = boundAccount,
            nowMs = nowMs,
        ) to identity

    private fun unsignedBrowserAuth(): GoogleDriveBrowserAuthManager = mockk(relaxed = true) {
        every { hasActiveSession() } returns false
        every { hasStoredCredentials() } returns false
        coEvery { ensureActiveFromStored() } returns false
    }

    @Test
    fun `silentSignIn short-circuits signed-out polls without repeating warnings`() = runTest {
        val state = MutableStateFlow<PrimaryGoogleAccountState>(PrimaryGoogleAccountState.Unbound)
        val (coordinator, identity) = buildCoordinator(state)
        val warnings = mutableListOf<String>()
        val tree = warnCollector(warnings)

        Timber.plant(tree)
        try {
            assertTrue(coordinator.silentSignIn(0) is AuthResult.Error)
            assertTrue(coordinator.isSilentSignInBackedOff())
            assertTrue(coordinator.silentSignIn(0) is AuthResult.Error)
            assertTrue(coordinator.silentSignIn(0) is AuthResult.Error)

            assertEquals(1, warnings.size)
            coVerify(exactly = 0) { identity.getAccessToken(any()) }
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `silentSignIn cools down negative result for bound account until cooldown expires`() = runTest {
        var now = INITIAL_NOW_MS
        val state = MutableStateFlow<PrimaryGoogleAccountState>(boundState("user@example.com"))
        val (coordinator, identity) = buildCoordinator(state, nowMs = { now })
        coEvery { identity.getAccessToken(any()) } returns null
        val warnings = mutableListOf<String>()
        val tree = warnCollector(warnings)

        Timber.plant(tree)
        try {
            assertTrue(coordinator.silentSignIn(0) is AuthResult.Error)
            assertTrue(coordinator.isSilentSignInBackedOff())

            now += HALF_COOLDOWN_MS
            assertTrue(coordinator.silentSignIn(0) is AuthResult.Error)
            assertEquals(1, warnings.size)
            coVerify(exactly = 1) { identity.getAccessToken(any()) }

            now = INITIAL_NOW_MS + GoogleDriveAuthCoordinator.SILENT_SIGN_IN_COOLDOWN_MS
            assertFalse(coordinator.isSilentSignInBackedOff())
            assertTrue(coordinator.silentSignIn(0) is AuthResult.Error)
            assertEquals(2, warnings.size)
            coVerify(exactly = 2) { identity.getAccessToken(any()) }
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `silentSignIn resets signed-out short-circuit immediately when account binds`() = runTest {
        val state = MutableStateFlow<PrimaryGoogleAccountState>(PrimaryGoogleAccountState.Unbound)
        val (coordinator, identity) = buildCoordinator(state)
        coEvery { identity.getAccessToken(any()) } returns GoogleAccessToken(
            token = "tok-1",
            scopes = setOf(GoogleScope.DRIVE),
            expiresAt = Instant.ofEpochMilli(TOKEN_EXPIRY_MS),
        )

        assertTrue(coordinator.silentSignIn(0) is AuthResult.Error)
        assertTrue(coordinator.isSilentSignInBackedOff())

        state.value = boundState("user@example.com")
        assertFalse(coordinator.isSilentSignInBackedOff())

        val result = coordinator.silentSignIn(0)
        assertTrue(result is AuthResult.Success)
        assertFalse(coordinator.isSilentSignInBackedOff())
        coVerify(exactly = 1) { identity.getAccessToken(any()) }
    }

    @Test
    fun `clearAuth and setGmsOnlyMode reset active negative-result backoff`() = runTest {
        val state = MutableStateFlow<PrimaryGoogleAccountState>(boundState("user@example.com"))
        val (coordinator, identity) = buildCoordinator(state)
        coEvery { identity.getAccessToken(any()) } returns null

        assertTrue(coordinator.silentSignIn(0) is AuthResult.Error)
        assertTrue(coordinator.isSilentSignInBackedOff())

        coordinator.clearAuth()
        assertFalse(coordinator.isSilentSignInBackedOff())

        assertTrue(coordinator.silentSignIn(0) is AuthResult.Error)
        assertTrue(coordinator.isSilentSignInBackedOff())

        coordinator.setGmsOnlyMode(true)
        assertFalse(coordinator.isSilentSignInBackedOff())
    }

    @Test
    fun `bound coordinator ignores a browser session of another account`() = runTest {
        val browser = mockk<GoogleDriveBrowserAuthManager>(relaxed = true) {
            every { hasActiveSession() } returns true
            every { peekStoredAccountEmail() } returns "other@example.com"
            every { hasStoredCredentials(any()) } returns false
            coEvery { ensureActiveFromStored(any()) } returns false
            coEvery { getFreshAccessToken() } returns "other-token"
        }
        val state = MutableStateFlow<PrimaryGoogleAccountState>(PrimaryGoogleAccountState.Unbound)
        val (coordinator, _) = buildCoordinator(state, browserAuth = browser, boundAccount = "wanted@example.com")

        assertFalse(coordinator.isAuthenticated())
        assertEquals(null, coordinator.accountEmail)
        assertEquals(null, coordinator.fetchAccessToken())
        coVerify(exactly = 0) { browser.getFreshAccessToken() }
    }

    @Test
    fun `bound coordinator ignores a primary account of another e-mail`() = runTest {
        val state = MutableStateFlow<PrimaryGoogleAccountState>(boundState("primary@example.com"))
        val (coordinator, identity) = buildCoordinator(state, boundAccount = "wanted@example.com")

        assertFalse(coordinator.isAuthenticated())
        assertEquals(null, coordinator.fetchAccessToken())
        coVerify(exactly = 0) { identity.getAccessToken(any()) }
    }

    @Test
    fun `bound coordinator serves the primary account when the e-mail matches`() = runTest {
        val state = MutableStateFlow<PrimaryGoogleAccountState>(boundState("Wanted@Example.com"))
        val (coordinator, identity) = buildCoordinator(state, boundAccount = "wanted@example.com")
        coEvery { identity.getAccessToken(any()) } returns GoogleAccessToken(
            token = "tok-primary",
            scopes = setOf(GoogleScope.DRIVE),
            expiresAt = Instant.ofEpochMilli(TOKEN_EXPIRY_MS),
        )

        assertTrue(coordinator.isAuthenticated())
        assertEquals("wanted@example.com", coordinator.accountEmail)
        assertEquals("tok-primary", coordinator.fetchAccessToken())
    }

    @Test
    fun `bound coordinator uses its own stored browser credential`() = runTest {
        val browser = mockk<GoogleDriveBrowserAuthManager>(relaxed = true) {
            every { hasActiveSession() } returns false
            every { hasStoredCredentials("wanted@example.com") } returns true
            coEvery { ensureActiveFromStored("wanted@example.com") } returns true
            coEvery { getFreshAccessToken() } returns "wanted-token"
        }
        val state = MutableStateFlow<PrimaryGoogleAccountState>(PrimaryGoogleAccountState.Unbound)
        val (coordinator, _) = buildCoordinator(state, browserAuth = browser, boundAccount = "wanted@example.com")

        assertTrue(coordinator.isAuthenticated())
        assertEquals("wanted-token", coordinator.fetchAccessToken())
    }

    @Test
    fun `fetchAccessToken forwards scopePolicy driveApiScopes verbatim`() = runTest {
        val state = MutableStateFlow<PrimaryGoogleAccountState>(boundState("user@example.com"))
        val fileOnlyScopes = setOf(GoogleScope.DRIVE_FILE)
        val (fileCoordinator, fileIdentity) = buildCoordinator(state, scopePolicy = fakeScopePolicy(fileOnlyScopes))
        coEvery { fileIdentity.getAccessToken(fileOnlyScopes) } returns GoogleAccessToken(
            token = "tok-file",
            scopes = fileOnlyScopes,
            expiresAt = Instant.ofEpochMilli(TOKEN_EXPIRY_MS),
        )

        assertEquals("tok-file", fileCoordinator.fetchAccessToken())
        coVerify(exactly = 1) { fileIdentity.getAccessToken(fileOnlyScopes) }

        val fullScopes = setOf(GoogleScope.DRIVE, GoogleScope.DRIVE_READONLY)
        val (fullCoordinator, fullIdentity) = buildCoordinator(state, scopePolicy = fakeScopePolicy(fullScopes))
        coEvery { fullIdentity.getAccessToken(fullScopes) } returns GoogleAccessToken(
            token = "tok-full",
            scopes = fullScopes,
            expiresAt = Instant.ofEpochMilli(TOKEN_EXPIRY_MS),
        )

        assertEquals("tok-full", fullCoordinator.fetchAccessToken())
        coVerify(exactly = 1) { fullIdentity.getAccessToken(fullScopes) }
    }

    private fun boundState(email: String) = PrimaryGoogleAccountState.Bound(
        PrimaryGoogleAccount(
            email = email,
            displayName = "User",
            photoUrl = null,
            grantedScopes = setOf(GoogleScope.DRIVE),
            boundAt = Instant.ofEpochMilli(INITIAL_NOW_MS),
        )
    )

    private fun warnCollector(target: MutableList<String>) = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            if (priority >= Log.WARN) target.add(message)
        }
    }

    private companion object {
        const val INITIAL_NOW_MS = 1_000_000L
        const val HALF_COOLDOWN_MS = 30_000L
        const val TOKEN_EXPIRY_MS = 2_000_000L
    }
}
