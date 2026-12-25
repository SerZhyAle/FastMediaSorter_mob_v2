package com.sza.fastmediasorter.data.cloud

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveHttpClient
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import com.sza.fastmediasorter.domain.identity.GoogleScope
import com.sza.fastmediasorter.domain.identity.GoogleTokenResult
import com.sza.fastmediasorter.domain.identity.PrimaryGoogleAccountState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.net.URL

/** S4427: the outcome of [GoogleDriveAuthCoordinator.fetchAppDataToken]. */
sealed interface AppDataToken {
    data class Token(val value: String) : AppDataToken

    /** Signed in, but `drive.appdata` was never granted to this app. */
    data object ConsentRequired : AppDataToken

    data object Unavailable : AppDataToken
}

/**
 * Owns Drive HTTP token plumbing for GoogleDriveRestClient.
 *
 * S0200 Phase 04b - token source switched to [GoogleIdentityRepository] (Credential Manager).
 * Old `GoogleSignIn` / `GoogleAuthUtil` calls are replaced by `identityRepository.getAccessToken`
 * and `invalidateToken`. Cached `accessToken` is kept as a synchronous read accessor for the
 * RestClient hot path; it is refreshed via [fetchTokenFromIdentity] on every suspend entry point.
 *
 * S0200 Phase 04c: legacy `GoogleSignIn` / `GoogleAuthUtil` stubs deleted. The only remaining
 * `GoogleSignIn*` references in the Drive cloud surface are doc-comments referring to the
 * historical context.
 */
class GoogleDriveAuthCoordinator(
    private val context: Context,
    private val httpClient: GoogleDriveHttpClient,
    private val identityRepository: GoogleIdentityRepository,
    private val browserAuthManager: GoogleDriveBrowserAuthManager,
    private val scopePolicy: GoogleDriveScopePolicy,
    // FMSAND-5674: non-null binds this coordinator to one account - a browser credential or the primary
    // account of any other e-mail yields no token instead of being used in its place.
    private val boundAccount: String? = null,
    private val nowMs: () -> Long = System::currentTimeMillis
) {

    private val driveScopes: Set<GoogleScope> get() = scopePolicy.driveApiScopes

    // S3040: appdata is minted on its own rather than added to driveScopes above - a session that
    // consented before S3040 still mints browsing tokens, and only the transfer queue fails.
    private val appDataScopes: Set<GoogleScope> = setOf(GoogleScope.DRIVE_APPDATA)

    private val tokenMutex = Mutex()

    @Volatile private var cachedAccessToken: String? = null

    @Volatile private var tokenTimestamp: Long = 0L

    @Volatile private var gmsOnlyMode: Boolean = false

    @Volatile private var lastSilentFailureAtMs: Long = 0L

    @Volatile private var lastSilentFailureStateKey: String? = null

    @Volatile private var signedOutWarnedStateKey: String? = null

    /** Synchronous read of the cached token. Always refresh via [fetchTokenFromIdentity] first. */
    val accessToken: String? get() = cachedAccessToken

    fun setGmsOnlyMode(enabled: Boolean): Boolean {
        val previous = gmsOnlyMode
        gmsOnlyMode = enabled
        if (previous != enabled) resetSilentSignInBackoff()
        Timber.d("Google Drive auth coordinator gmsOnlyMode set to $enabled")
        return previous
    }

    /**
     * Email of the account this coordinator answers for: the bound account when it is reachable,
     * else the live browser or primary account of an unbound coordinator, else null.
     */
    val accountEmail: String?
        get() = if (boundAccount != null) {
            boundAccount.takeIf { isAuthenticated() }
        } else {
            when {
                !gmsOnlyMode && browserAuthManager.hasActiveSession() -> browserAuthManager.peekStoredAccountEmail()
                identityRepository.state.value is PrimaryGoogleAccountState.Bound -> {
                    (identityRepository.state.value as PrimaryGoogleAccountState.Bound).account.email
                }

                !gmsOnlyMode -> browserAuthManager.peekStoredAccountEmail()
                else -> null
            }
        }

    fun isAuthenticated(): Boolean =
        if (gmsOnlyMode) {
            primaryUsable()
        } else {
            browserSessionUsable() || primaryUsable() || browserAuthManager.hasStoredCredentials(boundAccount)
        }

    private fun matchesBound(email: String?): Boolean =
        boundAccount == null || (email != null && email.equals(boundAccount, ignoreCase = true))

    /** A loaded browser credential that belongs to the bound account (any, when unbound). */
    private fun browserSessionUsable(): Boolean =
        !gmsOnlyMode && browserAuthManager.hasActiveSession() &&
            (boundAccount == null || matchesBound(browserAuthManager.peekStoredAccountEmail()))

    /** A primary Google account that belongs to the bound account (any, when unbound). */
    private fun primaryUsable(): Boolean {
        val bound = identityRepository.state.value as? PrimaryGoogleAccountState.Bound
        return bound != null && (boundAccount == null || matchesBound(bound.account.email))
    }

    fun captureToken(): String? = cachedAccessToken

    fun clearAuth() {
        cachedAccessToken = null
        tokenTimestamp = 0L
        resetSilentSignInBackoff()
    }

    /**
     * Fetch a fresh Drive access token from the identity domain.
     * Caches the value for synchronous reads in [accessToken]. Returns null when the primary
     * account is unbound or the identity-domain silent refresh failed.
     */
    suspend fun fetchAccessToken(): String? = tokenMutex.withLock {
        val token = resolveAccessToken()
        if (token != null) {
            cachedAccessToken = token
            tokenTimestamp = nowMs()
            resetSilentSignInBackoff()
        } else {
            cachedAccessToken = null
        }
        token
    }

    /**
     * S3040: a token carrying `drive.appdata`, for the cross-device transfer queue only.
     *
     * The browser session's token already covers the whole consented scope set, so that path is
     * reused as is; the GMS path mints a second, appdata-only token and never touches the cached
     * browsing token, which other Drive calls read synchronously.
     */
    suspend fun fetchAppDataToken(): AppDataToken {
        val browserSessionToken = if (!gmsOnlyMode && browserAuthManager.hasActiveSession()) {
            browserAuthManager.getFreshAccessToken()
        } else {
            null
        }
        return browserSessionToken?.let(AppDataToken::Token) ?: resolveAppDataTokenWithoutSession()
    }

    private suspend fun resolveAppDataTokenWithoutSession(): AppDataToken {
        val bound = identityRepository.state.value as? PrimaryGoogleAccountState.Bound
        val gms = when (bound) {
            null -> GoogleTokenResult.Unavailable
            else -> identityRepository.issueAccessToken(appDataScopes)
        }
        return when {
            gms is GoogleTokenResult.Granted -> AppDataToken.Token(gms.token.token)
            // S4427: the account is signed in and only the app folder grant is missing - a stored
            // browser credential would hide that, and the user could never be offered the grant.
            gms is GoogleTokenResult.ConsentRequired -> AppDataToken.ConsentRequired
            !gmsOnlyMode && browserAuthManager.ensureActiveFromStored() ->
                browserAuthManager.getFreshAccessToken()?.let(AppDataToken::Token) ?: AppDataToken.Unavailable
            else -> AppDataToken.Unavailable
        }
    }

    /**
     * Silent sign-in via identity domain - invalidate cached token, request a fresh one.
     * [webClientIdResId] is accepted for legacy API compatibility; Credential Manager owns the
     * client-id configuration so the parameter is ignored.
     */
    suspend fun silentSignIn(@Suppress("UNUSED_PARAMETER") webClientIdResId: Int): AuthResult {
        val stateKey = authStateKey()
        return when {
            !isAuthenticated() -> {
                if (signedOutWarnedStateKey != stateKey) {
                    signedOutWarnedStateKey = stateKey
                    lastSilentFailureStateKey = stateKey
                    lastSilentFailureAtMs = nowMs()
                    Timber.w(SILENT_SIGN_IN_NO_TOKEN_MSG)
                } else {
                    Timber.d("Silent sign-in skipped: Google Drive is not signed in")
                }
                AuthResult.Error(SILENT_SIGN_IN_NO_TOKEN_MSG)
            }
            isNegativeCooldownActive(stateKey) -> {
                Timber.d("Silent sign-in skipped: recent negative result cooldown active")
                AuthResult.Error(SILENT_SIGN_IN_NO_TOKEN_MSG)
            }
            else -> {
                val token = fetchAccessToken()
                if (token != null) {
                    Timber.i("Silent sign-in successful for Google Drive")
                    AuthResult.Success(
                        accountName = accountEmail ?: "Unknown",
                        credentialsJson = accountEmail.orEmpty()
                    )
                } else {
                    lastSilentFailureStateKey = stateKey
                    lastSilentFailureAtMs = nowMs()
                    Timber.w(SILENT_SIGN_IN_NO_TOKEN_MSG)
                    AuthResult.Error(SILENT_SIGN_IN_NO_TOKEN_MSG)
                }
            }
        }
    }

    /**
     * True while [silentSignIn] would short-circuit without probing a token source - either the
     * signed-out state has not changed since the first miss or a negative-result cooldown is active.
     */
    internal fun isSilentSignInBackedOff(): Boolean {
        val stateKey = authStateKey()
        return if (!isAuthenticated()) {
            signedOutWarnedStateKey == stateKey
        } else {
            isNegativeCooldownActive(stateKey)
        }
    }

    private fun isNegativeCooldownActive(stateKey: String): Boolean =
        lastSilentFailureStateKey == stateKey &&
            lastSilentFailureAtMs > 0L &&
            nowMs() - lastSilentFailureAtMs < SILENT_SIGN_IN_COOLDOWN_MS

    private fun authStateKey(): String {
        val boundEmail = (identityRepository.state.value as? PrimaryGoogleAccountState.Bound)?.account?.email
        val browserActive = browserSessionUsable()
        val browserStored = !gmsOnlyMode && browserAuthManager.hasStoredCredentials(boundAccount)
        return "$gmsOnlyMode|$boundEmail|$browserActive|$browserStored"
    }

    private fun resetSilentSignInBackoff() {
        lastSilentFailureAtMs = 0L
        lastSilentFailureStateKey = null
        signedOutWarnedStateKey = null
    }

    /**
     * Issue a Drive token from the currently bound primary account. Falls back to silent refresh
     * via [identityRepository.getAccessToken]. Returns AuthResult.Error when the primary account
     * is unbound - caller surfaces this so the user signs in through the Settings card.
     */
    suspend fun authenticate(@Suppress("UNUSED_PARAMETER") webClientIdResId: Int): AuthResult {
        val token = fetchAccessToken()
        return if (token != null) {
            AuthResult.Success(
                accountName = accountEmail ?: "Unknown",
                credentialsJson = accountEmail.orEmpty()
            )
        } else {
            AuthResult.Error("Re-authentication required. Please re-add this Google Drive resource.")
        }
    }

    private fun shouldRefreshToken(): Boolean {
        if (tokenTimestamp == 0L) return false
        return nowMs() - tokenTimestamp > TOKEN_REFRESH_THRESHOLD_MS
    }

    /** Pre-emptive refresh past the 50-minute threshold to avoid 401 mid-operation. */
    suspend fun ensureTokenFresh(@Suppress("UNUSED_PARAMETER") webClientIdResId: Int) {
        if (shouldRefreshToken()) {
            Timber.d("Token is old (>50 min), proactively refreshing Google Drive auth state..")
            fetchAccessToken()
        }
    }

    /**
     * S0200 Phase 04b: existing call from RestClient.initialize() - identity-domain owns the
     * persistence of the primary account; this just verifies that a Drive token is reachable now.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun initializeFromStored(credentialsJson: String, webClientIdResId: Int): Boolean {
        if (gmsOnlyMode) {
            return fetchAccessToken() != null
        }
        val restoredBrowser = browserAuthManager.restoreCredentialBlob(credentialsJson)
        val ok = if (restoredBrowser) {
            browserAuthManager.getFreshAccessToken() != null
        } else {
            fetchAccessToken() != null
        }
        if (ok) {
            resetSilentSignInBackoff()
            Timber.d("Initialized Google Drive authentication state")
        } else {
            Timber.w("No Google Drive token source was available during initializeFromStored")
        }
        return ok
    }

    /**
     * Authenticated Drive request with bounded retry on 401. Delegates the HTTP call to
     * [httpClient.makeAuthenticatedRequest]; this layer adds the silent-refresh recursion via
     * the identity domain.
     */
    suspend fun makeAuthenticatedRequest(
        url: URL,
        method: String,
        token: String,
        webClientIdResId: Int,
        body: String? = null,
        retryCount: Int = 0
    ): GoogleDriveHttpClient.ApiResponse {
        val response = httpClient.makeAuthenticatedRequest(url, method, token, body)

        if (isRetryableRateOrServerError(response.httpCode) && retryCount < TOKEN_MAX_RETRY_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            val delayMs = computeBackoffMs(response.retryAfterSeconds, retryCount)
            Timber.w("Drive HTTP ${response.httpCode}; retrying in ${delayMs}ms (attempt ${retryCount + 1})")
            delay(delayMs)
            return makeAuthenticatedRequest(url, method, token, webClientIdResId, body, retryCount + 1)
        }

        if (response.httpCode == HTTP_UNAUTHORIZED && retryCount < TOKEN_MAX_RETRY_ATTEMPTS) {
            Timber.w(
                "Received 401 Unauthorized (attempt ${retryCount + 1}/$TOKEN_MAX_RETRY_ATTEMPTS). " +
                    "Attempting Google Drive token refresh.."
            )

            if (retryCount > 0) delay(TOKEN_RETRY_DELAY_MS)

            val newToken = refreshForRetry()
            if (newToken != null) {
                Timber.i("Silent refresh successful. Retrying request (attempt ${retryCount + 2})..")
                return makeAuthenticatedRequest(url, method, newToken, webClientIdResId, body, retryCount + 1)
            }

            if (retryCount < TOKEN_MAX_RETRY_ATTEMPTS - 1) {
                Timber.w("Silent refresh failed, but will retry again..")
                delay(TOKEN_RETRY_DELAY_MS)
                return makeAuthenticatedRequest(url, method, token, webClientIdResId, body, retryCount + 1)
            }

            Timber.e("All retry attempts exhausted ($TOKEN_MAX_RETRY_ATTEMPTS attempts). Returning 401.")
            return GoogleDriveHttpClient.ApiResponse(
                isSuccess = false,
                httpCode = HTTP_UNAUTHORIZED,
                data = null,
                errorMessage = context.getString(
                    R.string.cloud_auth_required,
                    context.getString(R.string.google_drive)
                )
            )
        }

        return response
    }

    private fun isRetryableRateOrServerError(httpCode: Int?): Boolean =
        httpCode == HTTP_TOO_MANY_REQUESTS || (httpCode != null && httpCode in HTTP_SERVER_MIN..HTTP_SERVER_MAX)

    private fun computeBackoffMs(retryAfterSeconds: Long?, retryCount: Int): Long {
        val defaultDelay = (BACKOFF_BASE_MS shl retryCount).coerceAtMost(MAX_RETRY_DELAY_MS)
        val headerMs = retryAfterSeconds?.takeIf { it > 0L }?.let { it * MS_PER_SECOND }
        return (headerMs ?: defaultDelay).coerceIn(BACKOFF_BASE_MS, MAX_RETRY_DELAY_MS)
    }

    private suspend fun resolveAccessToken(): String? {
        if (browserSessionUsable()) {
            return browserAuthManager.getFreshAccessToken()
        }

        if (primaryUsable()) {
            val token = identityRepository.getAccessToken(driveScopes)?.token
            if (token != null) {
                return token
            }
            // S0746: the GMS identity path could not mint a Drive token (e.g. alias account whose
            // id-token email is not a device AccountManager name -> ACCOUNT_NOT_PRESENT). Do NOT
            // clear the browser store - it can hold an independently-valid OAuth credential that
            // mints tokens via a refresh grant. Fall through to it instead.
        }

        // A bound coordinator loads only the credential stored for its own account: loading any other
        // would answer with another account's token.
        if (!gmsOnlyMode && browserAuthManager.ensureActiveFromStored(boundAccount)) {
            return browserAuthManager.getFreshAccessToken()
        }

        return null
    }

    private suspend fun refreshForRetry(): String? {
        if (browserSessionUsable()) {
            return browserAuthManager.getFreshAccessToken()
        }

        // Another account's cached primary token is not this coordinator's to invalidate.
        if (boundAccount == null || primaryUsable()) identityRepository.invalidateToken()
        return resolveAccessToken()
    }

    companion object {
        private const val TOKEN_REFRESH_THRESHOLD_MS = 50 * 60 * 1000L  // 50 minutes
        internal const val SILENT_SIGN_IN_COOLDOWN_MS = 60_000L
        private const val SILENT_SIGN_IN_NO_TOKEN_MSG =
            "Silent sign-in failed: no Google Drive token source returned a token"
        private const val TOKEN_MAX_RETRY_ATTEMPTS = 3
        private const val TOKEN_RETRY_DELAY_MS = 2000L
        private const val BACKOFF_BASE_MS = 1000L
        private const val MAX_RETRY_DELAY_MS = 30_000L
        private const val MS_PER_SECOND = 1000L
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_SERVER_MIN = 500
        private const val HTTP_SERVER_MAX = 599
    }
}
