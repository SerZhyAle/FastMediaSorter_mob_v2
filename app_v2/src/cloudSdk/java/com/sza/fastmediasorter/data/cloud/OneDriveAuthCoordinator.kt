package com.sza.fastmediasorter.data.cloud

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Base64
import com.microsoft.identity.client.AuthenticationCallback
import com.microsoft.identity.client.IAccount
import com.microsoft.identity.client.IAuthenticationResult
import com.microsoft.identity.client.IPublicClientApplication
import com.microsoft.identity.client.ISingleAccountPublicClientApplication
import com.microsoft.identity.client.PublicClientApplication
import com.microsoft.identity.client.SilentAuthenticationCallback
import com.microsoft.identity.client.exception.MsalDeclinedScopeException
import com.microsoft.identity.client.exception.MsalException
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.applyTimeouts
import com.sza.fastmediasorter.core.security.SecretMasker
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.util.getPackageInfoCompat
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.resume

/**
 * Owns the MSAL authentication state and Graph HTTP plumbing for OneDriveRestClient.
 *
 * State held here (was previously in OneDriveRestClient):
 *   - msalApp (ISingleAccountPublicClientApplication)
 *   - accessToken, accountEmail, tokenTimestamp
 *
 * Responsibilities:
 *   - MSAL application initialization
 *   - silent + interactive sign-in with MsalDeclinedScopeException recovery
 *   - silent token refresh (proactive + 401-driven)
 *   - authenticated Graph requests with bounded retry on 401
 *   - registering the signed-in account in NetworkCredentialsEntity
 *
 * The client delegates every auth/HTTP concern here and stays focused on Graph endpoint
 * shaping, JSON parsing, and the CloudStorageClient surface.
 *
 * Extracted to keep OneDriveRestClient below the 1000-line cap.
 */
class OneDriveAuthCoordinator(
    private val context: Context,
    private val networkCredentialsRepository: NetworkCredentialsRepository,
    private val applicationScope: CoroutineScope
) {

    // S3814: MSAL callbacks on Main and IO workers write token, email and timestamp together,
    // so they live in one immutable value swapped atomically.
    private data class TokenState(
        val accessToken: String? = null,
        val accountEmail: String? = null,
        val timestamp: Long = 0L
    )

    // A lock, not AtomicReference.updateAndGet (API 24): the legacy flavor (minSdk 23) mounts this file.
    @Volatile
    private var tokenState = TokenState()
    private val tokenLock = Any()

    @Volatile
    private var msalApp: ISingleAccountPublicClientApplication? = null
    private val msalInitMutex = Mutex()
    private val restoreMutex = Mutex()

    val accessToken: String? get() = tokenState.accessToken
    var accountEmail: String?
        get() = tokenState.accountEmail
        internal set(value) = updateTokenState { it.copy(accountEmail = value) }
    private val tokenTimestamp: Long get() = tokenState.timestamp

    fun isAuthenticated(): Boolean = accessToken != null

    private fun updateTokenState(transform: (TokenState) -> TokenState) = synchronized(tokenLock) {
        tokenState = transform(tokenState)
    }

    private fun storeToken(result: IAuthenticationResult, includeEmail: Boolean = true) = updateTokenState {
        it.copy(
            accessToken = result.accessToken,
            timestamp = System.currentTimeMillis(),
            accountEmail = if (includeEmail) result.account.username else it.accountEmail
        )
    }

    /** Drop in-memory token + email. Used by signOut after server revocation is queued. */
    fun clearAuth() = updateTokenState { it.copy(accessToken = null, accountEmail = null) }

    /** Returns the captured access token (for revocation queueing). */
    fun captureToken(): String? = accessToken

    /** Reset the local MSAL session and clear in-memory state on Main thread. */
    suspend fun signOutLocal(onError: (Exception) -> Unit) {
        val app = obtainMsalApp()
        withContext(Dispatchers.Main) {
            try {
                app?.signOut(object : ISingleAccountPublicClientApplication.SignOutCallback {
                    override fun onSignOut() {
                        Timber.d("OneDrive sign-out successful")
                    }
                    override fun onError(exception: MsalException) {
                        Timber.e(exception, "Sign-out error")
                    }
                })
                clearAuth()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to sign out")
                onError(e)
            }
        }
    }

    /** Returns the one MSAL application, creating it once even when several callers race here. */
    private suspend fun obtainMsalApp(): ISingleAccountPublicClientApplication? =
        msalApp ?: msalInitMutex.withLock { msalApp ?: createMsalApp()?.also { msalApp = it } }

    private suspend fun createMsalApp(): ISingleAccountPublicClientApplication? {
        val runtimeConfigFile = withContext(Dispatchers.IO) {
            resolveRuntimeMsalConfigFile()
        }
        return suspendCancellableCoroutine { continuation ->
            val listener = object : IPublicClientApplication.ISingleAccountApplicationCreatedListener {
                override fun onCreated(application: ISingleAccountPublicClientApplication) {
                    Timber.d("MSAL app initialized successfully")
                    continuation.resume(application)
                }

                override fun onError(exception: MsalException) {
                    Timber.e(exception, "MSAL initialization failed")
                    continuation.resume(null)
                }
            }
            if (runtimeConfigFile != null) {
                PublicClientApplication.createSingleAccountPublicClientApplication(
                    context,
                    runtimeConfigFile,
                    listener
                )
            } else {
                PublicClientApplication.createSingleAccountPublicClientApplication(
                    context,
                    R.raw.msal_config,
                    listener
                )
            }
        }
    }

    @Suppress("DEPRECATION", "PackageManagerGetSignatures")
    private fun resolveRuntimeMsalConfigFile(): File? = runCatching {
        val pm = context.packageManager
        val pkg = context.packageName
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfoCompat(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo
                ?.apkContentsSigners
        } else {
            pm.getPackageInfoCompat(pkg, PackageManager.GET_SIGNATURES).signatures
        }
        val firstCert = signatures?.firstOrNull()
        val signatureHash = firstCert?.let { cert ->
            val digest = MessageDigest.getInstance(MSAL_SIGNATURE_DIGEST).digest(cert.toByteArray())
            Base64.encodeToString(digest, Base64.NO_WRAP)
        }
        val candidateUri = signatureHash?.let { hash ->
            Uri.Builder()
                .scheme(MSAL_REDIRECT_SCHEME)
                .authority(MSAL_REDIRECT_HOST)
                .appendPath(hash)
                .build()
        }
        val hasManifestFilter = candidateUri?.let { uri ->
            pm.queryIntentActivitiesCompat(
                Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addCategory(Intent.CATEGORY_BROWSABLE)
                }
            ).any { it.activityInfo?.packageName == pkg }
        } == true
        if (hasManifestFilter && candidateUri != null) {
            val rawJson = context.resources.openRawResource(R.raw.msal_config)
                .bufferedReader()
                .use { it.readText() }
            val json = JSONObject(rawJson)
            val targetRedirectUri = candidateUri.toString()
            if (!json.optString(KEY_REDIRECT_URI).equals(targetRedirectUri, ignoreCase = true)) {
                json.put(KEY_REDIRECT_URI, targetRedirectUri)
                File(context.cacheDir, RUNTIME_MSAL_CONFIG_FILE).apply {
                    writeText(json.toString())
                }
            } else {
                null
            }
        } else {
            null
        }
    }.onFailure { error ->
        Timber.w(error, "Failed to resolve runtime MSAL config; using raw resource")
    }.getOrNull()

    suspend fun authenticate(): AuthResult = withContext(Dispatchers.IO) {
        try {
            val app = obtainMsalApp() ?: return@withContext AuthResult.Error("Failed to initialize MSAL")

            val account = app.currentAccount.currentAccount
            Timber.d("OneDrive authenticate: cachedAccount=${account?.username ?: "none"}")
            if (account != null) {
                val result = acquireTokenSilently(account)
                if (result != null) {
                    storeToken(result)
                    Timber.i("OneDrive silent auth success: $accountEmail")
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
                Timber.d("OneDrive: no cached account, interactive sign-in required")
            }

            // Interactive flow must be initiated from an Activity via signIn(..)
            AuthResult.Error("Interactive sign-in required")
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "OneDrive authentication failed")
            AuthResult.Error("Authentication failed: ${e.message}")
        }
    }

    /** Initialize MSAL on demand (sync), then dispatch to interactive sign-in. */
    fun signIn(activity: Activity, callback: (AuthResult) -> Unit) {
        val ready = msalApp
        if (ready != null) {
            signInWithApp(activity, ready, callback)
            return
        }
        Timber.d("MSAL not yet initialized, initializing before signIn..")
        applicationScope.launch(Dispatchers.Main) {
            val app = obtainMsalApp()
            if (app == null) {
                callback(AuthResult.Error("MSAL initialization failed"))
            } else {
                signInWithApp(activity, app, callback)
            }
        }
    }

    /** If an account is cached, sign it out first (so MSAL prompts fresh), then sign in interactively. */
    private fun signInWithApp(
        activity: Activity,
        app: ISingleAccountPublicClientApplication,
        callback: (AuthResult) -> Unit
    ) {
        // S3527: `currentAccount` is a blocking call MSAL refuses on the main thread; swallowing that
        // refusal as "no account" sent a cached account straight into signIn, which MSAL rejects.
        app.getCurrentAccountAsync(object : ISingleAccountPublicClientApplication.CurrentAccountCallback {
            override fun onAccountLoaded(activeAccount: IAccount?) {
                if (activeAccount == null) {
                    signInInternal(activity, app, callback)
                } else {
                    signOutThenSignIn(activity, app, callback)
                }
            }

            override fun onAccountChanged(priorAccount: IAccount?, currentAccount: IAccount?) = Unit

            override fun onError(exception: MsalException) {
                Timber.w(exception, "Cached OneDrive account lookup failed, trying interactive sign-in")
                signInInternal(activity, app, callback)
            }
        })
    }

    private fun signOutThenSignIn(
        activity: Activity,
        app: ISingleAccountPublicClientApplication,
        callback: (AuthResult) -> Unit
    ) {
        Timber.d("Account already exists, signing out before interactive sign-in")
        app.signOut(object : ISingleAccountPublicClientApplication.SignOutCallback {
            override fun onSignOut() = signInInternal(activity, app, callback)
            override fun onError(exception: MsalException) {
                Timber.e(exception, "Sign-out failed during re-login attempt")
                callback(AuthResult.Error("Re-login failed during sign-out: ${exception.message}"))
            }
        })
    }

    private fun signInInternal(
        activity: Activity,
        app: ISingleAccountPublicClientApplication,
        callback: (AuthResult) -> Unit
    ) {
        Timber.d("OneDrive signInInternal: starting interactive login, scopes=${SCOPES.toList()}")
        val signInCallback = object : AuthenticationCallback {
            override fun onSuccess(authenticationResult: IAuthenticationResult) {
                applicationScope.launch(Dispatchers.Main) {
                    callback(handleAuthenticationResult(authenticationResult))
                }
            }

            override fun onError(exception: MsalException) {
                if (exception is MsalDeclinedScopeException) {
                    val grantedScopes = exception.grantedScopes
                    if (grantedScopes.contains(SCOPE_FILES_READ_WRITE_ALL)) {
                        // Interactive login partially succeeded - try silent auth with whatever was granted
                        Timber.w("Interactive declined scopes, proceeding with granted: $grantedScopes")
                        applicationScope.launch(Dispatchers.IO) {
                            // The UI waits on this callback; an escaped exception would leave it spinning.
                            try {
                                completeDeclinedScopeSignIn(app, grantedScopes, callback)
                            } catch (e: MsalException) {
                                failDeclinedScopeSignIn(e, callback)
                            } catch (e: InterruptedException) {
                                failDeclinedScopeSignIn(e, callback)
                            }
                        }
                        return
                    }
                }

                Timber.e(exception, "Interactive sign-in failed")
                callback(AuthResult.Error("Sign-in failed: ${exception.message}"))
            }

            override fun onCancel() {
                Timber.d("Interactive sign-in cancelled")
                callback(AuthResult.Cancelled)
            }
        }
        @Suppress("DEPRECATION")
        app.signIn(activity, null, SCOPES, signInCallback)
    }

    private suspend fun failDeclinedScopeSignIn(e: Exception, callback: (AuthResult) -> Unit) {
        Timber.e(e, "Silent sign-in with granted scopes failed")
        withContext(Dispatchers.Main) { callback(AuthResult.Error("Sign-in failed: ${e.message}")) }
    }

    private suspend fun completeDeclinedScopeSignIn(
        app: ISingleAccountPublicClientApplication,
        grantedScopes: List<String>,
        callback: (AuthResult) -> Unit
    ) {
        val currentAccount = app.currentAccount.currentAccount
        if (currentAccount == null) {
            withContext(Dispatchers.Main) { callback(AuthResult.Error("Partial success but no account")) }
            return
        }
        val result = acquireTokenSilently(currentAccount, grantedScopes.toTypedArray())
        val authResult = if (result != null) {
            handleAuthenticationResult(result)
        } else {
            AuthResult.Error("Failed to acquire token with granted scopes after interactive login")
        }
        withContext(Dispatchers.Main) {
            callback(authResult)
        }
    }

    /** Silent token acquisition with MsalDeclinedScopeException retry on a reduced scope set. */
    private suspend fun acquireTokenSilently(
        account: IAccount,
        scopes: Array<String> = SCOPES
    ): IAuthenticationResult? = suspendCancellableCoroutine { continuation ->
        val app = msalApp ?: run {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }

        val scopesToUse = scopes.ifEmpty { SCOPES }

        @Suppress("DEPRECATION")
        app.acquireTokenSilentAsync(
            scopesToUse,
            account.authority,
            object : SilentAuthenticationCallback {
                override fun onSuccess(authenticationResult: IAuthenticationResult) {
                    Timber.d("Silent token acquisition successful")
                    continuation.resume(authenticationResult)
                }

                override fun onError(exception: MsalException) {
                    if (exception is MsalDeclinedScopeException) {
                        val grantedScopes = exception.grantedScopes
                        if (grantedScopes.contains(SCOPE_FILES_READ_WRITE_ALL)) {
                            Timber.w(
                                "MsalDeclinedScopeException caught. Retrying with granted scopes: $grantedScopes"
                            )
                            app.acquireTokenSilentAsync(
                                grantedScopes.toTypedArray(),
                                account.authority,
                                object : SilentAuthenticationCallback {
                                    override fun onSuccess(res: IAuthenticationResult) {
                                        Timber.d("Retry silent auth with granted scopes successful")
                                        continuation.resume(res)
                                    }
                                    override fun onError(e: MsalException) {
                                        Timber.e(e, "Retry silent auth failed")
                                        continuation.resume(null)
                                    }
                                }
                            )
                            return
                        }
                    }
                    Timber.w(exception, "Silent token acquisition failed")
                    continuation.resume(null)
                }
            }
        )
    }

    /** Call from Activity after the user completes the OAuth flow. Persists account row in DB. */
    suspend fun handleAuthenticationResult(result: IAuthenticationResult?): AuthResult {
        return if (result != null) {
            storeToken(result)

            // Mirror sign-in into NetworkCredentialsEntity for the multi-account picker.
            accountEmail?.let { ensureAccountRegistered(it) }

            AuthResult.Success(
                accountName = accountEmail ?: "Unknown",
                credentialsJson = OneDriveRestClientUtils.serializeAccount(
                    result.account.username,
                    result.account.id,
                    result.account.authority
                )
            )
        } else {
            AuthResult.Error("Authentication failed or cancelled")
        }
    }

    private suspend fun ensureAccountRegistered(email: String) {
        try {
            val existing = networkCredentialsRepository.getByTypeAndAccountId(CloudProvider.ONEDRIVE.name, email)
            if (existing == null) {
                val entity = NetworkCredentialsEntity.create(
                    credentialId = java.util.UUID.randomUUID().toString(),
                    type = CloudProvider.ONEDRIVE.name,
                    server = "",
                    port = 0,
                    username = email,
                    plaintextPassword = "", // MSAL owns its own token cache
                    accountId = email
                )
                networkCredentialsRepository.insert(entity)
                Timber.d("Registered OneDrive account in database: $email")
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Failed to register OneDrive account in database: $email")
        }
    }

    /** Restore whichever MSAL session is cached. Returns true if an access token is ready. */
    suspend fun tryRestoreFromStorage(): Boolean = tryRestoreInternal(expectedEmail = null)

    /** Restore the cached MSAL session for [email] (falls back to the single cached account). */
    suspend fun tryRestoreForAccount(email: String): Boolean = tryRestoreInternal(expectedEmail = email)

    private fun matchesCurrentSession(expectedEmail: String?): Boolean {
        if (!isAuthenticated()) return false
        return expectedEmail.isNullOrBlank() ||
            accountEmail.isNullOrBlank() ||
            accountEmail.equals(expectedEmail, ignoreCase = true)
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
            val app = obtainMsalApp() ?: return@withContext false
            val account = app.currentAccount.currentAccount
            if (account == null) {
                Timber.d("OneDrive restore: no cached MSAL account")
                return@withContext false
            }
            if (!expectedEmail.isNullOrBlank() && !account.username.equals(expectedEmail, ignoreCase = true)) {
                Timber.w(
                    "OneDrive restore: expected=${SecretMasker.mask(expectedEmail)}, " +
                        "cached=${SecretMasker.mask(account.username)}; restoring active account"
                )
            }
            val result = acquireTokenSilently(account)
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

    /** Initialize from a stored credentials JSON. Returns true if a fresh token was acquired. */
    suspend fun initializeFromStored(credentialsJson: String): Boolean = withContext(Dispatchers.IO) {
        restoreMutex.withLock {
            try {
                val app = obtainMsalApp() ?: return@withLock false
                val account = app.currentAccount.currentAccount

                if (account == null) {
                    Timber.w("No account signed in")
                    return@withLock false
                }

                val username = OneDriveRestClientUtils.deserializeAccount(credentialsJson)
                if (username.isNotEmpty() && !account.username.equals(username, ignoreCase = true)) {
                    Timber.w("Stored account ($username) doesn't match current account (${account.username})")
                    return@withLock false
                }

                val result = acquireTokenSilently(account)
                if (result != null) {
                    storeToken(result)
                    accountEmail?.let { ensureAccountRegistered(it) }
                    Timber.d("OneDrive initialized successfully with account: ${result.account.username}")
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
        if (tokenTimestamp == 0L) return false
        return System.currentTimeMillis() - tokenTimestamp > TOKEN_REFRESH_THRESHOLD_MS
    }

    /** Pre-emptively refresh the token if it is near expiry, to avoid 401 mid-operation. */
    suspend fun ensureTokenFresh() {
        if (!shouldRefreshToken()) return
        Timber.d("Token is old (>50 min), proactively refreshing..")
        val app = msalApp ?: return
        val account = try { app.currentAccount.currentAccount } catch (e: Exception) {
            Timber.w(e, "Failed to get current account for token refresh")
            return
        } ?: return

        val result = acquireTokenSilently(account)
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
        val app = obtainMsalApp()
        val account = app?.currentAccount?.currentAccount
        val refreshedToken = if (app != null && account != null) {
            acquireTokenSilently(account)?.also { storeToken(it, includeEmail = false) }?.accessToken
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
    ): OneDriveRestClientUtils.ApiResponse = if (responseCode in 200..299) {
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
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_SERVER_MIN = 500
        private const val HTTP_SERVER_MAX = 599
        private const val MSAL_SIGNATURE_DIGEST = "SHA"
        private const val MSAL_REDIRECT_SCHEME = "msauth"
        private const val MSAL_REDIRECT_HOST = "com.sza.fastmediasorter"
        private const val KEY_REDIRECT_URI = "redirect_uri"
        private const val RUNTIME_MSAL_CONFIG_FILE = "msal_config_runtime.json"
    }
}
