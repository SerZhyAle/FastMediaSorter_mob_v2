package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.core.logging.CorrelationContext
import com.sza.fastmediasorter.core.logging.StructuredLogger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Helper class for cloud storage authentication management.
 *
 * Handles:
 * - Getting authenticated cloud clients with auto-restoration
 * - Automatic silent re-authentication on auth failures
 * - Retrying operations after successful re-auth
 *
 * Delegates state tracking to [CloudAuthStateMachine] (P3 / B1 Unified Auth).
 */
@Singleton
class CloudAuthenticationHelper @Inject constructor(
    private val googleDriveClient: GoogleDriveRestClient,
    private val dropboxClient: DropboxClient,
    private val oneDriveClient: OneDriveRestClient,
    /** Unified auth state machine - updated on every auth/restore outcome. */
    private val authStateMachine: CloudAuthStateMachine,
    /** FMSAND-5674: the client of one account, for a request that names one. */
    private val accountClients: CloudAccountClients,
    private val ownerResolver: CloudOwnerAccountResolver
) {

    /**
     * Result of getting cloud client
     */
    sealed class CloudClientResult {
        data class Success(val client: CloudStorageClient) : CloudClientResult()
        data class AuthRequired(val provider: CloudProvider) : CloudClientResult()
        data object NotSupported : CloudClientResult()
    }

    /**
     * Get cloud client for provider, initializing from stored credentials if needed.
     * Also updates [CloudAuthStateMachine] state for observability.
     *
     * @return CloudClientResult with client if authenticated, AuthRequired if needs auth
     */
    suspend fun getCloudClientResult(provider: CloudProvider): CloudClientResult {
        val client = when (provider) {
            CloudProvider.GOOGLE_DRIVE -> googleDriveClient
            CloudProvider.DROPBOX -> dropboxClient
            CloudProvider.ONEDRIVE -> oneDriveClient
        }

        // Check if already authenticated
        if (client.isAuthenticated()) {
            return CloudClientResult.Success(client)
        }

        return CorrelationContext.start("cloud-restore", mapOf("provider" to provider.name)) {
            // Delegate restore to the unified auth state machine
            val smResult = authStateMachine.authenticateOrRestore(provider)

            when (smResult) {
                is CloudResult.Success -> {
                    StructuredLogger.i("Auto-restored client via state machine", "provider" to provider.name, "account" to smResult.data)
                    CloudClientResult.Success(client)
                }
                is CloudResult.Error -> {
                    StructuredLogger.w("State machine failed to restore client", "provider" to provider.name, "msg" to smResult.message)
                    CloudClientResult.AuthRequired(provider)
                }
            }
        }
    }

    /**
     * Get cloud client for provider, initializing from stored credentials if needed.
     * @return CloudStorageClient if authenticated, null otherwise
     */
    suspend fun getCloudClient(provider: CloudProvider): CloudStorageClient? {
        return when (val result = getCloudClientResult(provider)) {
            is CloudClientResult.Success -> result.client
            else -> null
        }
    }

    /**
     * Execute operation with automatic re-authentication on auth errors.
     * If operation fails with authentication error, attempts silent re-authentication and retries once.
     *
     * @param provider Cloud provider
     * @param operation Suspending operation that returns CloudResult<T>
     * @return Operation result or null if re-auth failed/cancelled
     */
    suspend fun <T> executeWithAutoReauth(
        provider: CloudProvider,
        operation: suspend (CloudStorageClient) -> CloudResult<T>
    ): CloudResult<T>? {
        val client = getCloudClient(provider) ?: return null

        val result = operation(client)

        // Check if authentication error (covers English and localized reauth prompts)
        if (result is CloudResult.Error && isAuthError(result.message)) {
            StructuredLogger.w("Auth error detected, attempting silent re-auth", "provider" to provider.name)
            authStateMachine.onAuthError(provider, result.message)

            return CorrelationContext.start("cloud-reauth", mapOf("provider" to provider.name)) {
                // Attempt silent re-authentication via state machine
                val smResult = authStateMachine.authenticateOrRestore(provider)

                when (smResult) {
                    is CloudResult.Success -> {
                        StructuredLogger.i("Silent re-auth successful, retrying")
                        operation(client)  // Retry once
                    }
                    is CloudResult.Error -> {
                        StructuredLogger.e("Re-auth failed", "msg" to smResult.message)
                        null
                    }
                }
            }
        }

        return result
    }

    /**
     * [executeWithAutoReauth] for a request bound to [accountKey] (FMSAND-5674). A blank key keeps the
     * provider-level behaviour. A keyed request never falls back to another account: an auth error
     * drops the account's client, acquires it once more and retries once, and a failed acquire ends
     * the request with null. [CloudAuthStateMachine] is not consulted because it keeps one state per
     * provider, so an error of one account would mark every account of the provider failed.
     */
    suspend fun <T> executeWithAutoReauth(
        provider: CloudProvider,
        accountKey: String?,
        operation: suspend (CloudStorageClient) -> CloudResult<T>
    ): CloudResult<T>? {
        if (accountKey.isNullOrBlank()) return executeWithAutoReauth(provider, operation)
        val result = readyClient(provider, accountKey)?.let { operation(it) }
        return if (result is CloudResult.Error && isAuthError(result.message)) {
            StructuredLogger.w("Auth error detected, re-acquiring the account client", "provider" to provider.name)
            accountClients.release(provider, accountKey)
            readyClient(provider, accountKey)?.let { operation(it) }
        } else {
            result
        }
    }

    /** The client of one account with a live session, or null when that account needs a sign-in. */
    suspend fun getCloudClient(provider: CloudProvider, accountKey: String?): CloudStorageClient? =
        if (accountKey.isNullOrBlank()) getCloudClient(provider) else readyClient(provider, accountKey)

    /**
     * The account a parsed cloud location runs in: the one it names, else its owner among the stored
     * resources ([OwnerAccount.None] is the provider's default account, [OwnerAccount.Ambiguous] means
     * two accounts could own it).
     */
    suspend fun ownerAccount(info: CloudPathParser.CloudPathInfo): OwnerAccount =
        info.accountKey?.let { OwnerAccount.Account(it) } ?: ownerResolver.accountFor(info.provider, info.fileId)

    /** [executeWithAutoReauth] in the account of [info]; null, like a failed re-auth, when it cannot be told. */
    suspend fun <T> executeWithAutoReauth(
        info: CloudPathParser.CloudPathInfo,
        operation: suspend (CloudStorageClient) -> CloudResult<T>
    ): CloudResult<T>? = when (val owner = ownerAccount(info)) {
        OwnerAccount.Ambiguous -> null
        is OwnerAccount.Account -> executeWithAutoReauth(info.provider, owner.key, operation)
        OwnerAccount.None -> executeWithAutoReauth(info.provider, null, operation)
    }

    /** [getCloudClient] in the account of [info]; null when that account needs a sign-in or cannot be told. */
    suspend fun getCloudClient(info: CloudPathParser.CloudPathInfo): CloudStorageClient? =
        when (val owner = ownerAccount(info)) {
            OwnerAccount.Ambiguous -> null
            is OwnerAccount.Account -> getCloudClient(info.provider, owner.key)
            OwnerAccount.None -> getCloudClient(info.provider, null)
        }

    private suspend fun readyClient(provider: CloudProvider, accountKey: String): CloudStorageClient? =
        (accountClients.acquire(provider, accountKey) as? CloudAccountClient.Ready)?.client

    private fun isAuthError(message: String): Boolean =
        AUTH_ERROR_MARKERS.any { marker -> message.contains(marker, ignoreCase = true) }

    private companion object {
        val AUTH_ERROR_MARKERS = listOf(
            "not authenticated",
            "authentication required",
            "sign-in required",
            "re-auth",
            "unauthorized",
            "401"
        )
    }
}


