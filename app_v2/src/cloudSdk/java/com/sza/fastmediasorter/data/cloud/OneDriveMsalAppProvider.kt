package com.sza.fastmediasorter.data.cloud

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Base64
import com.microsoft.identity.client.AcquireTokenParameters
import com.microsoft.identity.client.AcquireTokenSilentParameters
import com.microsoft.identity.client.AuthenticationCallback
import com.microsoft.identity.client.IAccount
import com.microsoft.identity.client.IAuthenticationResult
import com.microsoft.identity.client.IMultipleAccountPublicClientApplication
import com.microsoft.identity.client.IPublicClientApplication
import com.microsoft.identity.client.Prompt
import com.microsoft.identity.client.PublicClientApplication
import com.microsoft.identity.client.SilentAuthenticationCallback
import com.microsoft.identity.client.exception.MsalDeclinedScopeException
import com.microsoft.identity.client.exception.MsalException
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.security.SecretMasker
import com.sza.fastmediasorter.util.getPackageInfoCompat
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** Outcome of an interactive MSAL sign-in attempt. */
sealed interface OneDriveInteractiveOutcome {
    data class Success(val result: IAuthenticationResult) : OneDriveInteractiveOutcome
    data class DeclinedScopes(
        val grantedScopes: List<String>,
        val account: IAccount?
    ) : OneDriveInteractiveOutcome
    data class Error(val message: String) : OneDriveInteractiveOutcome
    data object Cancelled : OneDriveInteractiveOutcome
}

/**
 * Abstraction over the shared MSAL multi-account application and per-account token generations.
 * Kept as a clean interface so [OneDriveAuthCoordinator] can be unit-tested without an Android Context or live MSAL.
 */
interface OneDriveMsalSessionStore {
    suspend fun ensureInitialized(): Boolean
    suspend fun loadAccounts(): List<IAccount>
    suspend fun findAccount(email: String): IAccount?
    suspend fun listAccountEmails(): List<String>
    suspend fun acquireTokenSilently(
        account: IAccount,
        scopes: Array<String>,
        forceRefresh: Boolean = false
    ): IAuthenticationResult?
    fun acquireTokenInteractive(
        activity: Activity,
        scopes: Array<String>,
        loginHint: String?,
        callback: (OneDriveInteractiveOutcome) -> Unit
    )
    suspend fun removeAccount(account: IAccount): Boolean
    fun generationFor(email: String): Long
    fun bumpGeneration(email: String)
}

/**
 * Owns the single [IMultipleAccountPublicClientApplication] for the process so per-account
 * [OneDriveAuthCoordinator] instances share MSAL's token cache without racing on initialization
 * or signing out each other's accounts.
 */
@Singleton
class OneDriveMsalAppProvider @Inject constructor(
    @param:ApplicationContext private val context: Context
) : OneDriveMsalSessionStore {

    @Volatile
    private var msalApp: IMultipleAccountPublicClientApplication? = null
    private val msalInitMutex = Mutex()
    private val generationLock = Any()
    private val generations = ConcurrentHashMap<String, Long>()

    override suspend fun ensureInitialized(): Boolean = obtainMsalApp() != null

    override suspend fun loadAccounts(): List<IAccount> {
        val app = obtainMsalApp() ?: return emptyList()
        return suspendCancellableCoroutine { continuation ->
            app.getAccounts(object : IPublicClientApplication.LoadAccountsCallback {
                override fun onTaskCompleted(result: List<IAccount>) {
                    if (continuation.isActive) continuation.resume(result)
                }

                override fun onError(exception: MsalException) {
                    Timber.w(exception, "Failed to load MSAL accounts")
                    if (continuation.isActive) continuation.resume(emptyList())
                }
            })
        }
    }

    override suspend fun findAccount(email: String): IAccount? {
        if (email.isBlank()) return null
        val accounts = loadAccounts()
        return accounts.firstOrNull { it.username.equals(email, ignoreCase = true) }
            ?: accounts.firstOrNull { it.id.equals(email, ignoreCase = true) }
    }

    override suspend fun listAccountEmails(): List<String> =
        loadAccounts()
            .mapNotNull { it.username.takeIf(String::isNotBlank) }
            .distinctBy { it.lowercase() }

    override suspend fun acquireTokenSilently(
        account: IAccount,
        scopes: Array<String>,
        forceRefresh: Boolean
    ): IAuthenticationResult? {
        val app = obtainMsalApp() ?: return null
        val scopesToUse = scopes.ifEmpty { OneDriveAuthCoordinator.SCOPES }
        return suspendCancellableCoroutine { continuation ->
            val params = AcquireTokenSilentParameters.Builder()
                .forAccount(account)
                .fromAuthority(account.authority)
                .withScopes(scopesToUse.toList())
                .forceRefresh(forceRefresh)
                .withCallback(object : SilentAuthenticationCallback {
                    override fun onSuccess(authenticationResult: IAuthenticationResult) {
                        Timber.d("Silent token acquisition successful")
                        if (continuation.isActive) continuation.resume(authenticationResult)
                    }

                    override fun onError(exception: MsalException) {
                        if (exception is MsalDeclinedScopeException) {
                            val grantedScopes = exception.grantedScopes
                            if (grantedScopes.contains(SCOPE_FILES_READ_WRITE_ALL)) {
                                Timber.w(
                                    "MsalDeclinedScopeException caught. Retrying with granted scopes: $grantedScopes"
                                )
                                retrySilentWithGrantedScopes(app, account, grantedScopes, continuation)
                                return
                            }
                        }
                        Timber.w(exception, "Silent token acquisition failed")
                        if (continuation.isActive) continuation.resume(null)
                    }
                })
                .build()
            app.acquireTokenSilentAsync(params)
        }
    }

    private fun retrySilentWithGrantedScopes(
        app: IMultipleAccountPublicClientApplication,
        account: IAccount,
        grantedScopes: List<String>,
        continuation: kotlin.coroutines.Continuation<IAuthenticationResult?>
    ) {
        val retryParams = AcquireTokenSilentParameters.Builder()
            .forAccount(account)
            .fromAuthority(account.authority)
            .withScopes(grantedScopes)
            .withCallback(object : SilentAuthenticationCallback {
                override fun onSuccess(res: IAuthenticationResult) {
                    Timber.d("Retry silent auth with granted scopes successful")
                    continuation.resume(res)
                }

                override fun onError(e: MsalException) {
                    Timber.e(e, "Retry silent auth failed")
                    continuation.resume(null)
                }
            })
            .build()
        app.acquireTokenSilentAsync(retryParams)
    }

    override fun acquireTokenInteractive(
        activity: Activity,
        scopes: Array<String>,
        loginHint: String?,
        callback: (OneDriveInteractiveOutcome) -> Unit
    ) {
        Timber.d("FMSAND-5680: onedrive interactive loginHintPresent=%s", !loginHint.isNullOrBlank())
        val app = msalApp
        if (app == null) {
            callback(OneDriveInteractiveOutcome.Error("MSAL initialization failed"))
            return
        }
        val scopesToUse = scopes.ifEmpty { OneDriveAuthCoordinator.SCOPES }
        val builder = AcquireTokenParameters.Builder()
            .startAuthorizationFromActivity(activity)
            .withScopes(scopesToUse.toList())
            .withPrompt(Prompt.SELECT_ACCOUNT)
        if (!loginHint.isNullOrBlank()) {
            builder.withLoginHint(loginHint)
        }
        builder.withCallback(object : AuthenticationCallback {
            override fun onSuccess(authenticationResult: IAuthenticationResult) {
                bumpGeneration(authenticationResult.account.username)
                callback(OneDriveInteractiveOutcome.Success(authenticationResult))
            }

            override fun onError(exception: MsalException) {
                if (exception is MsalDeclinedScopeException) {
                    val grantedScopes = exception.grantedScopes
                    if (grantedScopes.contains(SCOPE_FILES_READ_WRITE_ALL)) {
                        Timber.w("Interactive declined scopes, proceeding with granted: $grantedScopes")
                        val silentAccount = runCatching {
                            exception.silentParametersForGrantedScopes?.account
                        }.getOrNull()
                        callback(OneDriveInteractiveOutcome.DeclinedScopes(grantedScopes, silentAccount))
                        return
                    }
                }
                Timber.e(exception, "Interactive sign-in failed")
                callback(OneDriveInteractiveOutcome.Error("Sign-in failed: ${exception.message}"))
            }

            override fun onCancel() {
                Timber.d("Interactive sign-in cancelled")
                callback(OneDriveInteractiveOutcome.Cancelled)
            }
        })
        app.acquireToken(builder.build())
    }

    override suspend fun removeAccount(account: IAccount): Boolean {
        val app = obtainMsalApp() ?: return false
        val email = account.username
        return suspendCancellableCoroutine { continuation ->
            app.removeAccount(
                account,
                object : IMultipleAccountPublicClientApplication.RemoveAccountCallback {
                    override fun onRemoved() {
                        bumpGeneration(email)
                        Timber.d("OneDrive account removed: ${SecretMasker.mask(email)}")
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onError(exception: MsalException) {
                        Timber.e(exception, "Failed to remove OneDrive account")
                        if (continuation.isActive) continuation.resume(false)
                    }
                }
            )
        }
    }

    override fun generationFor(email: String): Long =
        generations[email.lowercase()] ?: 0L

    override fun bumpGeneration(email: String) {
        if (email.isBlank()) return
        val key = email.lowercase()
        synchronized(generationLock) {
            generations[key] = (generations[key] ?: 0L) + 1L
        }
    }

    private suspend fun obtainMsalApp(): IMultipleAccountPublicClientApplication? =
        msalApp ?: msalInitMutex.withLock { msalApp ?: createMsalApp()?.also { msalApp = it } }

    private suspend fun createMsalApp(): IMultipleAccountPublicClientApplication? {
        val runtimeConfigFile = withContext(Dispatchers.IO) {
            resolveRuntimeMsalConfigFile()
        }
        return suspendCancellableCoroutine { continuation ->
            val listener = object : IPublicClientApplication.IMultipleAccountApplicationCreatedListener {
                override fun onCreated(application: IMultipleAccountPublicClientApplication) {
                    Timber.d("MSAL multi-account app initialized successfully")
                    if (continuation.isActive) continuation.resume(application)
                }

                override fun onError(exception: MsalException) {
                    Timber.e(exception, "MSAL multi-account initialization failed")
                    if (continuation.isActive) continuation.resume(null)
                }
            }
            try {
                if (runtimeConfigFile != null) {
                    PublicClientApplication.createMultipleAccountPublicClientApplication(
                        context,
                        runtimeConfigFile,
                        listener
                    )
                } else {
                    PublicClientApplication.createMultipleAccountPublicClientApplication(
                        context,
                        R.raw.msal_config,
                        listener
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MsalException) {
                Timber.e(e, "MSAL initialization threw MsalException")
                if (continuation.isActive) continuation.resume(null)
            } catch (e: InterruptedException) {
                Timber.e(e, "MSAL initialization interrupted")
                if (continuation.isActive) continuation.resume(null)
            } catch (e: IllegalStateException) {
                Timber.e(e, "MSAL initialization threw IllegalStateException")
                if (continuation.isActive) continuation.resume(null)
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

    private companion object {
        const val SCOPE_FILES_READ_WRITE_ALL = "Files.ReadWrite.All"
        const val MSAL_SIGNATURE_DIGEST = "SHA"
        const val MSAL_REDIRECT_SCHEME = "msauth"
        const val MSAL_REDIRECT_HOST = "com.sza.fastmediasorter"
        const val KEY_REDIRECT_URI = "redirect_uri"
        const val RUNTIME_MSAL_CONFIG_FILE = "msal_config_runtime.json"
    }
}
