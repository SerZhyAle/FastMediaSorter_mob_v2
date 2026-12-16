package com.sza.fastmediasorter.data.cloud

import android.app.Activity
import android.content.Context
import com.microsoft.identity.client.IAccount
import com.microsoft.identity.client.IAuthenticationResult
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.applyTimeouts
import com.sza.fastmediasorter.core.security.SecretMasker
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL

/**
 * Owns the per-account MSAL authentication state and Graph HTTP plumbing for [OneDriveRestClientImpl].
 *
 * FMSAND-5680: Delegates MSAL lifecycle to the process-wide [OneDriveMsalSessionStore] while holding
 * an isolated [TokenState] for [boundAccount] (or whichever account the default client selects when
 * [boundAccount] is null).
 */
internal class OneDriveAuthCoordinator(
    private val context: Context,
    private val networkCredentialsRepository: NetworkCredentialsRepository,
    private val applicationScope: CoroutineScope,
    private val msalStore: OneDriveMsalSessionStore,
    private val boundAccount: String? = null
) {

    // S3814: MSAL callbacks on Main and IO workers write token, email, generation and timestamp
    // together, so they live in one immutable value swapped atomically.
    private data class TokenState(
        val accessToken: String? = null,
        val accountEmail: String? = null,
        val timestamp: Long = 0L,
        val generation: Long = 0L
    )

    // A lock, not AtomicReference.updateAndGet (API 24): the legacy flavor (minSdk 23) mounts this file.
    @Volatile
    private var tokenState = TokenState()
    private val tokenLock = Any()
    private val restoreMutex = Mutex()

    val accessToken: String? get() = currentValidState()?.accessToken
    var accountEmail: String?
        get() = tokenState.accountEmail
        internal set(value) = updateTokenState { it.copy(accountEmail = value) }

    fun isAuthenticated(): Boolean = currentValidState() != null

    private fun currentValidState(): TokenState? {
        val state = tokenState
        val email = state.accountEmail
        val valid = state.accessToken != null &&
            (email == null || state.generation == msalStore.generationFor(email))
        return if (valid) state else null
    }

    private fun updateTokenState(transform: (TokenState) -> TokenState) = synchronized(tokenLock) {
        tokenState = transform(tokenState)
    }

    private fun storeToken(result: IAuthenticationResult, includeEmail: Boolean = true) = updateTokenState {
        val email = if (includeEmail) result.account.username else (it.accountEmail ?: result.account.username)
        it.copy(
            accessToken = result.accessToken,
            timestamp = System.currentTimeMillis(),
            accountEmail = email,
            generation = msalStore.generationFor(email)
        )
    }

    /** Drop in-memory token + email. Used by signOut after server revocation is queued. */
    fun clearAuth() = updateTokenState { TokenState() }

    /** Returns the captured access token (for revocation queueing). */
    fun captureToken(): String? = accessToken

    /**
     * Remove only this coordinator's account from MSAL and clear in-memory state.
     * Leaves every other cached OneDrive account signed in.
     */
    suspend fun signOutLocal(onError: (Exception) -> Unit) {
        val targetEmail = boundAccount ?: accountEmail
        try {
            if (!targetEmail.isNullOrBlank()) {
                val account = msalStore.findAccount(targetEmail)
                if (account != null) {
                    val removed = msalStore.removeAccount(account)
                    if (!removed) {
                        Timber.w("OneDrive removeAccount returned false for ${SecretMasker.mask(targetEmail)}")
                    }
                }
            }
            clearAuth()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to sign out")
            onError(e)
        }
    }

    suspend fun authenticate(): AuthResult = withContext(Dispatchers.IO) {
        try {
            if (!msalStore.ensureInitialized()) {
                return@withContext AuthResult.Error("Failed to initialize MSAL")
            }

            val account = resolveTargetAccount(expectedEmail = boundAccount)
            Timber.d("OneDrive authenticate: cachedAccount=${SecretMasker.mask(account?.username)}")
            if (account != null) {
                val result = msalStore.acquireTokenSilently(account, SCOPES)
                if (result != null) {
                    storeToken(result)
                    accountEmail?.let { ensureAccountRegistered(it) }
                    Timber.i("OneDrive silent auth success: ${SecretMasker.mask(accountEmail)}")
                    return@withContext AuthResult.Success(
                        accountName = accountEmail ?: "Unknown",
                        credentialsJson = OneDriveRestClientUtils.serializeAccount(
                            result.account.username,
                            result.account.id,
                            result.account.authority
                        )
                    )
                }
                Timber.w("OneDrive silent auth failed, interactive sign-in required")
            } else {
                Timber.d("OneDrive: no matching cached account, interactive sign-in required")
            }

            AuthResult.Error("Interactive sign-in required")
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "OneDrive authentication failed")
            AuthResult.Error("Authentication failed: ${e.message}")
        }
    }

    /** Discover cached MSAL accounts and sync them into the app credentials repository. */
    suspend fun listCachedAccounts(): List<String> = withContext(Dispatchers.IO) {
        try {
            val emails = msalStore.listAccountEmails()
            emails.forEach { ensureAccountRegistered(it) }
            emails
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Failed to list cached OneDrive accounts")
            emptyList()
        }
    }

    /** Initialize MSAL on demand, then launch interactive sign-in without removing existing accounts. */
    fun signIn(activity: Activity, callback: (AuthResult) -> Unit) {
        applicationScope.launch(Dispatchers.IO) {
            val ready = msalStore.ensureInitialized()
            if (!ready) {
                withContext(Dispatchers.Main) {
                    callback(AuthResult.Error("MSAL initialization failed"))
                }
                return@launch
            }
            val beforeIds = msalStore.loadAccounts().map { it.id }.toSet()
            withContext(Dispatchers.Main) {
                msalStore.acquireTokenInteractive(activity, SCOPES, boundAccount) { outcome ->
                    handleInteractiveOutcome(outcome, beforeIds, callback)
                }
            }
        }
    }

    private fun handleInteractiveOutcome(
        outcome: OneDriveInteractiveOutcome,
        beforeIds: Set<String>,
        callback: (AuthResult) -> Unit
    ) {
        when (outcome) {
            is OneDriveInteractiveOutcome.Success -> {
                applicationScope.launch(Dispatchers.Main) {
                    callback(handleAuthenticationResult(outcome.result))
                }
            }
            is OneDriveInteractiveOutcome.DeclinedScopes -> {
                applicationScope.launch(Dispatchers.IO) {
                    completeDeclinedScopeSignIn(
                        grantedScopes = outcome.grantedScopes,
                        exceptionAccount = outcome.account,
                        beforeIds = beforeIds,
                        callback = callback
                    )
                }
            }
            is OneDriveInteractiveOutcome.Error -> {
                applicationScope.launch(Dispatchers.Main) {
                    callback(AuthResult.Error(outcome.message))
                }
            }
            OneDriveInteractiveOutcome.Cancelled -> {
                applicationScope.launch(Dispatchers.Main) {
                    callback(AuthResult.Cancelled)
                }
            }
        }
    }

    private suspend fun completeDeclinedScopeSignIn(
        grantedScopes: List<String>,
        exceptionAccount: IAccount?,
        beforeIds: Set<String>,
        callback: (AuthResult) -> Unit
    ) {
        try {
            val accounts = msalStore.loadAccounts()
            val targetAccount = exceptionAccount
                ?: boundAccount?.let { target ->
                    accounts.firstOrNull { it.username.equals(target, ignoreCase = true) }
                }
                ?: accounts.firstOrNull { it.id !in beforeIds }
                ?: accounts.lastOrNull()
            if (targetAccount == null) {
                withContext(Dispatchers.Main) { callback(AuthResult.Error("Partial success but no account")) }
                return
            }
            val result = msalStore.acquireTokenSilently(targetAccount, grantedScopes.toTypedArray())
            val authResult = if (result != null) {
                msalStore.bumpGeneration(result.account.username)
                handleAuthenticationResult(result)
            } else {
                AuthResult.Error("Failed to acquire token with granted scopes after interactive login")
            }
            withContext(Dispatchers.Main) {
                callback(authResult)
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Silent sign-in with granted scopes failed")
            withContext(Dispatchers.Main) { callback(AuthResult.Error("Sign-in failed: ${e.message}")) }
        }
    }

    /** Persist newly signed-in account in DB; store token locally when unbound or matching [boundAccount]. */
    suspend fun handleAuthenticationResult(result: IAuthenticationResult?): AuthResult {
        if (result == null) return AuthResult.Error("Authentication failed or cancelled")

        val username = result.account.username
        ensureAccountRegistered(username)
        if (boundAccount == null || username.equals(boundAccount, ignoreCase = true)) {
            storeToken(result)
        }

        return AuthResult.Success(
            accountName = username,
            credentialsJson = OneDriveRestClientUtils.serializeAccount(
                username,
                result.account.id,
                result.account.authority
            )
        )
    }

    private suspend fun ensureAccountRegistered(email: String) {
        if (email.isBlank()) return
        try {
            val existing = networkCredentialsRepository.getByTypeAndAccountId(CloudProvider.ONEDRIVE.name, email)
            if (existing == null) {
                val entity = NetworkCredentialsEntity.create(
                    credentialId = java.util.UUID.randomUUID().toString(),
                    type = CloudProvider.ONEDRIVE.name,
                    server = "",
                    port = 0,
                    username = email,
                    plaintextPassword = "",
                    accountId = email
                )
                networkCredentialsRepository.insert(entity)
                Timber.d("Registered OneDrive account in database: ${SecretMasker.mask(email)}")
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Failed to register OneDrive account in database: ${SecretMasker.mask(email)}")
        }
    }

    /** Restore this coordinator's account (or first cached account when unbound). */
    suspend fun tryRestoreFromStorage(): Boolean = tryRestoreInternal(expectedEmail = boundAccount)

    /** Restore the cached MSAL session for [email]; fails closed when [boundAccount] differs. */
    suspend fun tryRestoreForAccount(email: String): Boolean {
        Timber.d("FMSAND-5680: onedrive restore account=%s bound=%s", SecretMasker.mask(email), boundAccount != null)
        if (boundAccount != null && !boundAccount.equals(email, ignoreCase = true)) {
            Timber.w(
                "OneDrive restore: bound=${SecretMasker.mask(boundAccount)} refused request for " +
                    SecretMasker.mask(email)
            )
            return false
        }
        return tryRestoreInternal(expectedEmail = email)
    }

    private fun matchesCurrentSession(expectedEmail: String?): Boolean {
        val state = currentValidState() ?: return false
        val email = state.accountEmail
        val matchesBound = boundAccount == null || email.equals(boundAccount, ignoreCase = true)
        val matchesExpected = expectedEmail.isNullOrBlank() || email.equals(expectedEmail, ignoreCase = true)
        return matchesBound && matchesExpected
    }

    private suspend fun tryRestoreInternal(expectedEmail: String?): Boolean {
        if (matchesCurrentSession(expectedEmail)) return true
        return restoreMutex.withLock {
            if (matchesCurrentSession(expectedEmail)) {
                true
            } else {
                restoreFromMsalLocked(expectedEmail)
            }
        }
    }

    private suspend fun restoreFromMsalLocked(expectedEmail: String?): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!msalStore.ensureInitialized()) return@withContext false
            val account = resolveTargetAccount(expectedEmail)
            if (account == null) {
                Timber.d("OneDrive restore: no matching cached MSAL account")
                return@withContext false
            }
            if (!expectedEmail.isNullOrBlank() && !account.username.equals(expectedEmail, ignoreCase = true)) {
                Timber.w(
                    "OneDrive restore: expected=${SecretMasker.mask(expectedEmail)}, " +
                        "cached=${SecretMasker.mask(account.username)}; not restoring another account"
                )
                return@withContext false
            }
            val result = msalStore.acquireTokenSilently(account, SCOPES)
            if (result != null) {
                storeToken(result)
                accountEmail?.let { ensureAccountRegistered(it) }
                Timber.i("OneDrive session restored silently: ${SecretMasker.mask(accountEmail)}")
                true
            } else {
                Timber.w("OneDrive silent restore failed for ${SecretMasker.mask(account.username)}")
                false
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to restore OneDrive session from MSAL")
            false
        }
    }

    private suspend fun resolveTargetAccount(expectedEmail: String?): IAccount? {
        val accounts = msalStore.loadAccounts()
        if (accounts.isEmpty()) return null
        return if (expectedEmail.isNullOrBlank()) {
            // Mirror all cached accounts into DB so an upgraded single-account user sees them in the picker.
            accounts.forEach { acc -> acc.username.takeIf(String::isNotBlank)?.let { ensureAccountRegistered(it) } }
            val current = accountEmail
            accounts.firstOrNull { current != null && it.username.equals(current, ignoreCase = true) }
                ?: accounts.firstOrNull()
        } else {
            accounts.firstOrNull { it.username.equals(expectedEmail, ignoreCase = true) }
                ?: accounts.firstOrNull { it.id.equals(expectedEmail, ignoreCase = true) }
        }
    }

    /** Initialize from a stored credentials JSON. Returns true if a fresh token was acquired. */
    suspend fun initializeFromStored(credentialsJson: String): Boolean = withContext(Dispatchers.IO) {
        restoreMutex.withLock {
            try {
                if (!msalStore.ensureInitialized()) return@withLock false
                val username = OneDriveRestClientUtils.deserializeAccount(credentialsJson)
                val boundMismatch = boundAccount != null &&
                    username.isNotEmpty() &&
                    !boundAccount.equals(username, ignoreCase = true)
                if (boundMismatch) {
                    Timber.w("Stored account does not match bound account")
                    return@withLock false
                }
                val targetKey = username.ifEmpty { boundAccount.orEmpty() }
                val account = if (targetKey.isNotEmpty()) {
                    msalStore.findAccount(targetKey)
                } else {
                    msalStore.loadAccounts().firstOrNull()
                }
                if (account == null) {
                    Timber.w("No matching MSAL account signed in")
                    return@withLock false
                }

                val result = msalStore.acquireTokenSilently(account, SCOPES)
                if (result != null) {
                    storeToken(result)
                    accountEmail?.let { ensureAccountRegistered(it) }
                    Timber.d("OneDrive initialized successfully with account: ${SecretMasker.mask(accountEmail)}")
                    true
                } else {
                    Timber.w("Failed to acquire token silently")
                    false
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to initialize OneDrive client")
                false
            }
        }
    }

    private fun shouldRefreshToken(): Boolean {
        val state = currentValidState() ?: return true
        return state.timestamp != 0L && System.currentTimeMillis() - state.timestamp > TOKEN_REFRESH_THRESHOLD_MS
    }

    /** Pre-emptively refresh the token if it is near expiry, to avoid 401 mid-operation. */
    suspend fun ensureTokenFresh() {
        if (!shouldRefreshToken()) return
        val targetEmail = boundAccount ?: accountEmail ?: return
        Timber.d("Token is old or invalidated, proactively refreshing..")
        val account = msalStore.findAccount(targetEmail) ?: return
        val result = msalStore.acquireTokenSilently(account, SCOPES)
        if (result != null) {
            storeToken(result)
            Timber.i("Token proactively refreshed successfully")
        } else {
            Timber.w("Failed to proactively refresh token")
        }
    }

    /** Authenticated Graph request with bounded retry on 401 (silent refresh between attempts). */
    suspend fun makeAuthenticatedRequest(
        url: URL,
        method: String,
        token: String = accessToken ?: "",
        body: String? = null,
        retryCount: Int = 0
    ): OneDriveRestClientUtils.ApiResponse {
        var connection: HttpURLConnection? = null
        try {
            connection = url.openConnection() as HttpURLConnection
            connection.applyTimeouts()
            connection.requestMethod = method
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")

            if (body != null) {
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                connection.outputStream.bufferedWriter().use { it.write(body) }
            }

            val responseCode = connection.responseCode
            val locationHeader = connection.getHeaderField("Location")
            val retryAfterSeconds = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()

            if ((responseCode == HTTP_TOO_MANY_REQUESTS || responseCode in HTTP_SERVER_MIN..HTTP_SERVER_MAX) &&
                retryCount < TOKEN_MAX_RETRY_ATTEMPTS
            ) {
                connection.disconnect()
                currentCoroutineContext().ensureActive()
                val delayMs = computeBackoffMs(retryAfterSeconds, retryCount)
                Timber.w("OneDrive HTTP $responseCode; retrying in ${delayMs}ms (attempt ${retryCount + 1})")
                delay(delayMs)
                return makeAuthenticatedRequest(url, method, token, body, retryCount + 1)
            }

            if (responseCode == HTTP_UNAUTHORIZED && retryCount < TOKEN_MAX_RETRY_ATTEMPTS) {
                connection.disconnect()
                return retryUnauthorizedRequest(url, method, token, body, retryCount)
            }

            return buildApiResponse(connection, responseCode, locationHeader, retryAfterSeconds)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Request failed: $method ${OneDriveRestClientUtils.redactUrlForLog(url)}")
            return OneDriveRestClientUtils.ApiResponse(isSuccess = false, data = null, errorMessage = e.message)
        } finally {
            connection?.disconnect()
        }
    }

    private suspend fun retryUnauthorizedRequest(
        url: URL,
        method: String,
        token: String,
        body: String?,
        retryCount: Int
    ): OneDriveRestClientUtils.ApiResponse {
        Timber.w(
            "Received 401 Unauthorized (attempt ${retryCount + 1}/$TOKEN_MAX_RETRY_ATTEMPTS). " +
                "Attempting silent token refresh.."
        )
        if (retryCount > 0) delay(TOKEN_RETRY_DELAY_MS)
        val targetEmail = boundAccount ?: accountEmail
        val account = targetEmail?.let { msalStore.findAccount(it) }
        val refreshedToken = if (account != null) {
            msalStore.acquireTokenSilently(account, SCOPES, forceRefresh = true)
                ?.also { storeToken(it, includeEmail = false) }
                ?.accessToken
        } else {
            null
        }
        return if (refreshedToken != null) {
            Timber.i("Silent token refresh successful. Retrying request (attempt ${retryCount + 2})..")
            makeAuthenticatedRequest(url, method, refreshedToken, body, retryCount + 1)
        } else if (retryCount < TOKEN_MAX_RETRY_ATTEMPTS - 1) {
            Timber.w("Silent token refresh failed, but will retry again..")
            delay(TOKEN_RETRY_DELAY_MS)
            makeAuthenticatedRequest(url, method, token, body, retryCount + 1)
        } else {
            Timber.e("All retry attempts exhausted ($TOKEN_MAX_RETRY_ATTEMPTS attempts). Returning 401 error.")
            OneDriveRestClientUtils.ApiResponse(
                isSuccess = false,
                data = null,
                errorMessage = context.getString(R.string.cloud_auth_required, context.getString(R.string.onedrive)),
                httpCode = HTTP_UNAUTHORIZED
            )
        }
    }

    private fun buildApiResponse(
        connection: HttpURLConnection,
        responseCode: Int,
        locationHeader: String?,
        retryAfterSeconds: Long?
    ): OneDriveRestClientUtils.ApiResponse = if (responseCode in HTTP_SUCCESS_MIN..HTTP_SUCCESS_MAX) {
        val data = if (responseCode == HttpURLConnection.HTTP_NO_CONTENT) {
            ""
        } else {
            connection.inputStream?.bufferedReader()?.use { it.readText() }.orEmpty()
        }
        OneDriveRestClientUtils.ApiResponse(
            isSuccess = true,
            data = data,
            errorMessage = null,
            httpCode = responseCode,
            locationHeader = locationHeader,
            retryAfterSeconds = retryAfterSeconds
        )
    } else {
        val error = connection.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $responseCode"
        OneDriveRestClientUtils.ApiResponse(
            isSuccess = false,
            data = null,
            errorMessage = error,
            httpCode = responseCode,
            locationHeader = locationHeader,
            retryAfterSeconds = retryAfterSeconds
        )
    }

    private fun computeBackoffMs(retryAfterSeconds: Long?, retryCount: Int): Long {
        val defaultDelay = (BACKOFF_BASE_MS shl retryCount).coerceAtMost(MAX_RETRY_DELAY_MS)
        val headerMs = retryAfterSeconds?.takeIf { it > 0L }?.let { it * MS_PER_SECOND }
        return (headerMs ?: defaultDelay).coerceIn(BACKOFF_BASE_MS, MAX_RETRY_DELAY_MS)
    }

    companion object {
        private const val SCOPE_FILES_READ_WRITE_ALL = "Files.ReadWrite.All"

        // MSAL Android injects reserved OIDC scopes (offline_access, openid, profile) automatically;
        // requesting offline_access explicitly triggers MsalDeclinedScopeException on personal accounts.
        val SCOPES = arrayOf(SCOPE_FILES_READ_WRITE_ALL)
        private const val TOKEN_REFRESH_THRESHOLD_MS = 50 * 60 * 1000L  // 50 minutes
        private const val TOKEN_MAX_RETRY_ATTEMPTS = 3
        private const val TOKEN_RETRY_DELAY_MS = 2000L
        private const val BACKOFF_BASE_MS = 1000L
        private const val MAX_RETRY_DELAY_MS = 30_000L
        private const val MS_PER_SECOND = 1000L
        private const val HTTP_SUCCESS_MIN = 200
        private const val HTTP_SUCCESS_MAX = 299
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_SERVER_MIN = 500
        private const val HTTP_SERVER_MAX = 599
    }
}
