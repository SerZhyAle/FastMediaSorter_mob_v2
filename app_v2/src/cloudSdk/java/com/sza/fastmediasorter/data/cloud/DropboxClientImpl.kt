package com.sza.fastmediasorter.data.cloud

import android.content.Context
import com.dropbox.core.DbxException
import com.dropbox.core.DbxHost
import com.dropbox.core.DbxRequestConfig
import com.dropbox.core.IncludeGrantedScopes
import com.dropbox.core.android.Auth
import com.dropbox.core.http.OkHttp3Requestor
import com.dropbox.core.oauth.DbxCredential
import com.dropbox.core.v2.DbxClientV2
import com.dropbox.core.v2.files.CreateFolderErrorException
import com.dropbox.core.v2.files.FolderMetadata
import com.dropbox.core.v2.files.GetMetadataErrorException
import com.dropbox.core.v2.files.Metadata
import com.dropbox.core.v2.files.SearchMatchV2
import com.dropbox.core.v2.files.ThumbnailFormat
import com.dropbox.core.v2.files.ThumbnailSize
import com.dropbox.core.v2.files.UploadErrorException
import com.dropbox.core.v2.files.UploadSessionFinishErrorException
import com.dropbox.core.v2.files.WriteMode
import com.dropbox.core.v2.users.FullAccount
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.handingOffCloseable
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.helpers.DropboxAccountKeys
import com.sza.fastmediasorter.domain.model.MediaExtensions
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Dropbox API v2 client with OAuth 2.0 PKCE flow. Paths use "/" prefix; root = "". All ops on IO
 * dispatcher.
 *
 * S0403: lives in `src/cloudSdk` because it imports the Dropbox SDK directly. Shared code depends on
 * the [DropboxClient] contract in `src/main`, so a flavor that drops the SDK still compiles.
 */
@Suppress(
    "LargeClass",
    "TooManyFunctions",
    "TooGenericExceptionCaught",
    "MagicNumber",
    "MaxLineLength",
    "ReturnCount",
    "UnusedPrivateProperty"
)
@Singleton
class DropboxClientImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val networkCredentialsRepository: com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository,
    private val reachabilityGate: com.sza.fastmediasorter.core.network.NetworkReachabilityGate,
    private val lifecycleBootstrapper:
    dagger.Lazy<com.sza.fastmediasorter.data.network.lifecycle.NetworkLifecycleBootstrapper>,
    private val credentialsManager: com.sza.fastmediasorter.data.cloud.helpers.DropboxCredentialsManager,
) : DropboxClient {

    override val provider = CloudProvider.DROPBOX

    // S3814: client and account change as one value - two concurrent restores used to leave the
    // client of one account paired with the email of another. FMSAND-5673: the account id is the
    // identity; the email is a label only.
    private data class Session(val client: DbxClientV2, val accountId: String?, val email: String?)

    // AtomicReference.updateAndGet is API 24; the legacy flavor (minSdk 23) mounts this file.
    @Volatile
    private var session: Session? = null
    private val sessionLock = Any()
    private val restoreMutex = Mutex()

    private val dbxClient: DbxClientV2? get() = session?.client
    private val accountEmail: String? get() = session?.email

    /** Refresh the email only while [client] is still the live session; a sign-out in between wins. */
    private fun updateEmail(client: DbxClientV2, email: String?) = synchronized(sessionLock) {
        val current = session
        if (current?.client === client) session = current.copy(email = email)
    }

    @Volatile
    private var lastInitializationError: String? = null

    // App-bundled OkHttp3 (not system StandardHttpRequestor) - fixes TLS issues on devices with outdated system OkHttp or MITM proxies.
    private val dbxRequestConfig by lazy {
        val okHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
        DbxRequestConfig.newBuilder(APP_NAME)
            .withHttpRequestor(OkHttp3Requestor(okHttpClient))
            .build()
    }

    // Build-type overlays swap the Dropbox app key - credential restore must use the same key as PKCE flow.
    private val dropboxAppKey by lazy { context.getString(R.string.dropbox_app_key) }
    private val uploadSessionHelper = DropboxUploadSessionHelper()

    companion object {
        private const val APP_NAME = "FastMediaSorter/2.0"

        // Dropbox uses "" for root folder, not null
        private const val ROOT_PATH = ""

        // Retry logic for transient errors
        private const val RETRY_MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 2000L // 2 seconds between retries
        private const val MAX_LIST_PAGES = 100

        // S0235: request the folder-browsing scopes explicitly instead of relying on whatever
        // the Dropbox App Console happens to grant by default for PKCE tokens.
        private const val REQUIRED_METADATA_SCOPE = "files.metadata.read"
        private val REQUIRED_PKCE_SCOPES = listOf(
            REQUIRED_METADATA_SCOPE,
            "files.content.read",
            "files.content.write",
            "account_info.read"
        )

        // Common image extensions
        private val IMAGE_EXTENSIONS = MediaExtensions.IMAGE

        // Common video extensions
        private val VIDEO_EXTENSIONS = MediaExtensions.VIDEO

        // Common audio extensions
        private val AUDIO_EXTENSIONS = MediaExtensions.AUDIO

        /** Normalize path for Dropbox API - paths must start with "/" (root = ""). */
        private fun normalizeDropboxPath(path: String?): String {
            if (path.isNullOrEmpty() || path == "/" || path == ROOT_PATH) {
                return ROOT_PATH
            }
            // Ensure path starts with /
            return if (path.startsWith("/")) path else "/$path"
        }

        /**
         * The Dropbox path of a `cloud://dropbox..` location, with or without an account (FMSAND-5674:
         * the account suffix of the provider label is not part of the path), keeping the leading slash.
         */
        private fun pathAfterDropboxProvider(location: String): String =
            CloudLocations.parse(location)?.let { "/" + it.rest } ?: location.substringAfter("cloud://dropbox")

        // Dropbox addresses an item by a rooted path or by one of these tagged forms.
        private val ADDRESS_PREFIXES = listOf("/", "id:", "rev:", "ns:")

        /** S5196: a cloud path of one segment arrives without the leading slash Dropbox requires. */
        private fun metadataAddress(fileId: String): String =
            if (ADDRESS_PREFIXES.any { fileId.startsWith(it) }) fileId else "/$fileId"
    }

    // Save to both the single-account key and the per-account key (keyed by the account id).
    private suspend fun saveCredentials(json: String) {
        credentialsManager.saveCredentials(json, accountEmail, getAccountId())
    }

    private suspend fun loadStoredCredentials(): String? = credentialsManager.loadStoredCredentials()

    override fun getAccountId(): String? = session?.accountId

    /**
     * Restore the session of the account [accountKey] names (multi-account scan). Triggers network
     * lifecycle bootstrap on first Dropbox use. FMSAND-5673: a session matches by account id only,
     * and a key whose account has nothing stored answers `false` instead of serving another account.
     */
    override suspend fun tryRestoreForAccount(accountKey: String): Boolean = restoreMutex.withLock {
        val knownId = if (DropboxAccountKeys.isAccountId(accountKey)) {
            accountKey
        } else {
            credentialsManager.resolveLegacyKey(accountKey)
        }
        if (knownId != null && session?.accountId == knownId) return@withLock true
        lifecycleBootstrapper.get().ensureInitialized()
        reachabilityGate.requireAnyNetwork("Cloud-Dropbox")
        if (knownId != null && restoreAccountLocked(knownId)) {
            Timber.d("Dropbox client restored for account: $knownId")
            return@withLock true
        }
        !DropboxAccountKeys.isAccountId(accountKey) && restoreLegacyKeyLocked(accountKey)
    }

    private suspend fun restoreAccountLocked(accountId: String): Boolean {
        val stored = credentialsManager.loadAccountCredentials(accountId) ?: return false
        return initialize(stored) && session?.accountId == accountId
    }

    /**
     * Resolve an e-mail key an older build filed the account under: through the token stored under
     * that key, which names its own account; failing that, once, by the e-mail of the live or
     * last-saved session - the only clue left once that token is gone. Either way the key is linked
     * to the account id, so an e-mail is compared at most once per key.
     */
    private suspend fun restoreLegacyKeyLocked(legacyKey: String): Boolean {
        val ownToken = credentialsManager.loadAccountCredentials(legacyKey)
        val restored = if (ownToken != null && initialize(ownToken)) {
            true
        } else {
            (session != null || restoreFromStorageLocked()) && session?.email.equals(legacyKey, ignoreCase = true)
        }
        val linkedId = session?.accountId
        if (restored && linkedId != null) {
            credentialsManager.linkLegacyKey(legacyKey, linkedId)
            Timber.i("Dropbox legacy account key linked to $linkedId")
        }
        return restored
    }

    // The e-mail entry is the one an older build filed this account under (FMSAND-5673).
    private suspend fun clearStoredCredentials(ended: Session?) {
        credentialsManager.clearStoredCredentials(listOfNotNull(ended?.accountId, ended?.email))
    }

    override suspend fun tryRestoreFromStorage(): Boolean = restoreMutex.withLock { restoreFromStorageLocked() }

    private suspend fun restoreFromStorageLocked(): Boolean {
        if (dbxClient != null) return true

        val stored = loadStoredCredentials()
        if (stored != null) {
            val result = initialize(stored)
            if (result) {
                Timber.d("Dropbox client restored from stored credentials")
                return true
            }
        }
        return false
    }

    /** Start OAuth 2.0 PKCE flow - replaces legacy Auth.startOAuth2Authentication() that triggered Dropbox security alerts. */
    override fun startPkceAuthentication(activity: android.app.Activity, appKey: String) {
        Auth.startOAuth2PKCE(
            activity,
            appKey,
            dbxRequestConfig,
            DbxHost.DEFAULT,
            REQUIRED_PKCE_SCOPES,
            IncludeGrantedScopes.USER
        )
    }

    /** Start OAuth 2.0 flow (browser/Dropbox app). Call [finishAuthentication] when the user returns. */
    override suspend fun authenticate(): AuthResult {
        return withContext(Dispatchers.Main) {
            try {
                // FIRST: Try to restore from stored credentials
                if (dbxClient != null) {
                    // Already authenticated
                    return@withContext authSuccess(loadStoredCredentials() ?: "{}")
                }

                // Try to restore from encrypted storage
                val storedJson = loadStoredCredentials()
                if (storedJson != null) {
                    val restored = initialize(storedJson)
                    if (restored) {
                        Timber.d("Restored Dropbox client from encrypted storage")
                        return@withContext authSuccess(storedJson)
                    }
                }

                // SECOND: Check if already authenticated via PKCE (new method)
                val credential = Auth.getDbxCredential()
                if (credential != null) {
                    // Already authenticated, initialize client
                    val result = initializeWithCredential(credential)
                    if (result) {
                        return@withContext authSuccess(serializeCredential(credential))
                    }
                }

                // THIRD: Check legacy OAuth2 token
                val accessToken = Auth.getOAuth2Token()
                if (accessToken != null) {
                    val result = initializeWithAccessToken(accessToken)
                    if (result) {
                        return@withContext authSuccess(serializeAccessToken(accessToken))
                    }
                }

                // Need OAuth flow - must be initiated from Activity via AddResourceActivity
                AuthResult.Error("Re-authentication required. Please re-add this Dropbox resource.")
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Dropbox authentication failed")
                AuthResult.Error("Authentication failed: ${e.message}")
            }
        }
    }

    /** Call from Activity.onResume() after startPkceAuthentication() to complete the OAuth flow. */
    override suspend fun finishAuthentication(): AuthResult {
        return withContext(Dispatchers.Main) {
            try {
                // Try PKCE credential first (new method)
                val credential = Auth.getDbxCredential()
                if (credential != null) {
                    val grantedScopes = Auth.getScope()
                    Timber.i("Dropbox PKCE finished, granted scopes: %s", grantedScopes ?: "<not reported>")
                    if (!hasRequiredMetadataScope(grantedScopes) && !canListFiles(credential)) {
                        return@withContext AuthResult.Error(
                            "Dropbox sign-in did not grant files.metadata.read. Sign in again after enabling Dropbox app permissions."
                        )
                    }
                    val result = initializeWithCredential(credential)
                    if (result) {
                        return@withContext authSuccess(serializeCredential(credential))
                    } else {
                        return@withContext AuthResult.Error(
                            lastInitializationError ?: "Failed to initialize Dropbox client"
                        )
                    }
                }

                // Try legacy OAuth2 token
                val accessToken = Auth.getOAuth2Token()
                if (accessToken != null) {
                    val result = initializeWithAccessToken(accessToken)
                    if (result) {
                        return@withContext authSuccess(serializeAccessToken(accessToken))
                    } else {
                        return@withContext AuthResult.Error(
                            lastInitializationError ?: "Failed to initialize Dropbox client"
                        )
                    }
                }

                AuthResult.Cancelled
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to finish Dropbox authentication")
                AuthResult.Error(buildUserFriendlyErrorMessage(e))
            }
        }
    }

    private fun hasRequiredMetadataScope(scopeGrant: String?): Boolean {
        if (scopeGrant.isNullOrBlank()) return false
        return scopeGrant
            .split(' ', ',')
            .any { it.equals(REQUIRED_METADATA_SCOPE, ignoreCase = true) }
    }

    // S3520: the scope string is the token response's optional `scope` field, so its absence
    // proves nothing - ask Dropbox whether the token can list files before rejecting a sign-in.
    private suspend fun canListFiles(credential: DbxCredential): Boolean = withContext(Dispatchers.IO) {
        try {
            DbxClientV2(dbxRequestConfig, credential).files().listFolderBuilder("").withLimit(1L).start()
            true
        } catch (e: DbxException) {
            Timber.w(e, "Dropbox token cannot list files; %s is missing", REQUIRED_METADATA_SCOPE)
            false
        }
    }

    /** Make [client] the live session, file its account and persist [credentialsJson] under the account id. */
    private suspend fun adoptSession(client: DbxClientV2, credentialsJson: String): FullAccount {
        // Verifies the connection and names the account the token belongs to.
        val account = client.users().currentAccount
        session = Session(client, account.accountId, account.email)
        registerAccountInDatabase(account)
        saveCredentials(credentialsJson)
        lastInitializationError = null
        return account
    }

    private fun authSuccess(credentialsJson: String) = AuthResult.Success(
        accountName = accountEmail ?: "Unknown",
        credentialsJson = credentialsJson,
        accountId = getAccountId()
    )

    private suspend fun initializeWithCredential(credential: DbxCredential): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val client = DbxClientV2(dbxRequestConfig, credential)
                val account = adoptSession(client, serializeCredential(credential))
                Timber.d("Dropbox client initialized for account: ${account.accountId}")
                true
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to initialize Dropbox client")
                logTlsDiagnostics(e, "initialize_with_credential")
                lastInitializationError = buildUserFriendlyErrorMessage(e)
                false
            }
        }
    }

    private suspend fun initializeWithAccessToken(accessToken: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val client = DbxClientV2(dbxRequestConfig, accessToken)
                val account = adoptSession(client, serializeAccessToken(accessToken))
                Timber.d("Dropbox client initialized with access token for account: ${account.accountId}")
                true
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to initialize Dropbox client with access token")
                logTlsDiagnostics(e, "initialize_with_access_token")
                lastInitializationError = buildUserFriendlyErrorMessage(e)
                false
            }
        }
    }

    private fun serializeAccessToken(accessToken: String): String =
        DropboxClientUtils.serializeAccessToken(accessToken)

    private fun serializeCredential(credential: DbxCredential): String =
        DropboxClientUtils.serializeCredential(credential)

    private fun deserializeCredential(json: String): DbxCredential? =
        DropboxClientUtils.deserializeCredential(json, dropboxAppKey)

    /**
     * File [account] under its account id, labelled for the account picker. FMSAND-5673: the row an
     * older build filed under the e-mail is rewritten in place rather than joined by a second row.
     */
    private suspend fun registerAccountInDatabase(account: FullAccount) {
        val type = CloudProvider.DROPBOX.name
        val email: String? = account.email
        val label = DropboxAccountKeys.label(email ?: account.accountId, account.team?.name)
        val existing = networkCredentialsRepository.getByTypeAndAccountId(type, account.accountId)
            ?: email?.let { networkCredentialsRepository.getByTypeAndAccountId(type, it) }
        when {
            existing == null -> {
                val entity = com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity.create(
                    credentialId = java.util.UUID.randomUUID().toString(),
                    type = type,
                    server = "",
                    port = 0,
                    username = label,
                    plaintextPassword = "", // Dropbox uses EncryptedSharedPreferences
                    accountId = account.accountId
                )
                networkCredentialsRepository.insert(entity)
                Timber.d("Registered Dropbox account in database: ${account.accountId}")
            }
            existing.accountId != account.accountId || existing.username != label -> {
                networkCredentialsRepository.update(existing.copy(accountId = account.accountId, username = label))
                Timber.i("Dropbox account row re-filed under ${account.accountId}")
            }
        }
    }

    private fun buildUserFriendlyErrorMessage(error: Throwable): String =
        DropboxClientUtils.buildUserFriendlyErrorMessage(error)

    private fun dropboxReauthRequiredMessage(): String =
        context.getString(R.string.cloud_auth_required, context.getString(R.string.dropbox))

    private fun downloadFailedMessage(): String =
        context.getString(R.string.download_failed, context.getString(R.string.error_reason_unknown))

    private fun logTlsDiagnostics(error: Throwable, stage: String) =
        DropboxClientUtils.logTlsDiagnostics(error, stage)

    private suspend fun <T> withRetry(operation: String, block: suspend () -> T): T =
        DropboxClientUtils.withRetry(operation, RETRY_MAX_ATTEMPTS, RETRY_DELAY_MS, block)

    override suspend fun initialize(credentialsJson: String): Boolean {
        return try {
            val obj = JSONObject(credentialsJson)

            // Check if it's a legacy access token
            if (obj.optString("type") == "legacy") {
                val accessToken = obj.getString("access_token")
                return initializeWithAccessToken(accessToken)
            }

            // Try PKCE credential
            val credential = deserializeCredential(credentialsJson) ?: return false
            initializeWithCredential(credential)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to initialize Dropbox client from stored credentials")
            false
        }
    }

    override fun isAuthenticated(): Boolean = dbxClient != null

    override suspend fun testConnection(): CloudResult<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                // Test connection by getting account info
                val account = client.users().currentAccount
                updateEmail(client, account.email)
                CloudResult.Success(true)
            } catch (e: DbxException) {
                Timber.e(e, "Dropbox connection test failed")
                logTlsDiagnostics(e, "test_connection_dbx_exception")
                CloudResult.Error(buildUserFriendlyErrorMessage(e), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error during connection test")
                logTlsDiagnostics(e, "test_connection_exception")
                CloudResult.Error(buildUserFriendlyErrorMessage(e), e)
            }
        }
    }

    /** Cached email when available; otherwise fetches from server. */
    override suspend fun getAccountEmail(): String? {
        accountEmail?.let { return it }

        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext null
                withRetry("getAccountEmail") {
                    val email = client.users().currentAccount.email
                    updateEmail(client, email)
                    email
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to get account email")
                null
            }
        }
    }

    override suspend fun listFiles(
        folderId: String?,
        pageToken: String?
    ): CloudResult<Pair<List<CloudFile>, String?>> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val path = normalizeDropboxPath(folderId)
                val result = withRetry("listFiles") {
                    if (!pageToken.isNullOrEmpty()) {
                        client.files().listFolderContinue(pageToken)
                    } else {
                        client.files().listFolder(path)
                    }
                }

                val cloudFiles = result.entries.map { metadata ->
                    metadataToCloudFile(metadata, path)
                }

                val nextToken = if (result.hasMore) result.cursor else null

                CloudResult.Success(cloudFiles to nextToken)
            } catch (e: DbxException) {
                Timber.e(e, "Failed to list files in folder: $folderId")
                CloudResult.Error(context.getString(R.string.cloud_list_files_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error listing files")
                CloudResult.Error(context.getString(R.string.cloud_list_files_failed), e)
            }
        }
    }

    override suspend fun listFolders(parentFolderId: String?): CloudResult<List<CloudFile>> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val path = normalizeDropboxPath(parentFolderId)
                val allFolders = mutableListOf<CloudFile>()
                var result = withRetry("listFolders") {
                    client.files().listFolder(path)
                }
                var pageCount = 1
                allFolders += result.entries
                    .filterIsInstance<FolderMetadata>()
                    .map { metadata -> metadataToCloudFile(metadata, path) }
                while (result.hasMore && pageCount < MAX_LIST_PAGES) {
                    ensureActive()
                    val cursor = result.cursor
                    result = withRetry("listFoldersContinue") {
                        client.files().listFolderContinue(cursor)
                    }
                    allFolders += result.entries
                        .filterIsInstance<FolderMetadata>()
                        .map { metadata -> metadataToCloudFile(metadata, path) }
                    pageCount++
                }

                CloudResult.Success(allFolders)
            } catch (e: DbxException) {
                Timber.e(e, "Failed to list folders in: $parentFolderId")
                CloudResult.Error(buildUserFriendlyErrorMessage(e), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error listing folders")
                CloudResult.Error(buildUserFriendlyErrorMessage(e), e)
            }
        }
    }

    override suspend fun getFileMetadata(fileId: String): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val address = metadataAddress(fileId)
                val metadata = withRetry("getFileMetadata") {
                    client.files().getMetadata(address)
                }
                val parentPath = address.substringBeforeLast('/', "")

                CloudResult.Success(metadataToCloudFile(metadata, parentPath))
            } catch (e: GetMetadataErrorException) {
                Timber.e(e, "File not found: $fileId")
                CloudResult.Error(
                    context.getString(R.string.error_reason_not_found),
                    e,
                    isNotFound = e.errorValue.isPath && e.errorValue.pathValue.isNotFound
                )
            } catch (e: DbxException) {
                Timber.e(e, "Failed to get file metadata: $fileId")
                CloudResult.Error(context.getString(R.string.cloud_metadata_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error getting metadata")
                CloudResult.Error(context.getString(R.string.cloud_metadata_failed), e)
            }
        }
    }

    override suspend fun downloadFile(
        fileId: String,
        outputStream: OutputStream,
        progressCallback: ((TransferProgress) -> Unit)?
    ): CloudResult<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                // Parse cloud:// path to extract Dropbox-relative path
                // Explicitly check for "cloud://dropbox" prefix
                // Normalize fileId to remove leading slash first (fixes issue where fileId comes as /cloud://...)
                val normalizedFileId = fileId.removePrefix("/")
                val rawPath = if (normalizedFileId.startsWith("cloud://dropbox")) {
                    pathAfterDropboxProvider(normalizedFileId)
                } else {
                    normalizedFileId
                }

                // Trim all leading slashes
                val trimmedPath = rawPath.trimStart { it == '/' }

                // Ensure single leading slash
                val dropboxPath = if (trimmedPath.isEmpty()) "" else "/$trimmedPath"

                Timber.d(
                    "DropboxClient.downloadFile DEBUG: fileId='$fileId', rawPath='$rawPath', " +
                        "trimmedPath='$trimmedPath', dropboxPath='$dropboxPath'"
                )

                val downloader = withRetry("downloadFile") {
                    client.files().download(dropboxPath)
                }
                val metadata = downloader.result
                val totalBytes = metadata.size
                var bytesTransferred = 0L

                downloader.inputStream.use { input ->
                    val buffer = ByteArray(65536) // 64KB buffer for better network throughput
                    var bytesRead: Int

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        ensureActive()
                        outputStream.write(buffer, 0, bytesRead)
                        bytesTransferred += bytesRead

                        progressCallback?.invoke(
                            TransferProgress(bytesTransferred, totalBytes)
                        )
                    }
                }

                outputStream.flush()
                Timber.d("Successfully downloaded file: $dropboxPath ($bytesTransferred bytes)")
                CloudResult.Success(true)
            } catch (e: DbxException) {
                Timber.e(e, "Failed to download file: $fileId")
                CloudResult.Error(downloadFailedMessage(), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error downloading file")
                CloudResult.Error(downloadFailedMessage(), e)
            }
        }
    }

    override suspend fun uploadFile(
        inputStream: InputStream,
        fileName: String,
        mimeType: String,
        parentFolderId: String?,
        fileSize: Long,
        progressCallback: ((TransferProgress) -> Unit)?
    ): CloudResult<CloudFile> = uploadFile(
        inputStream = inputStream,
        fileName = fileName,
        mimeType = mimeType,
        parentFolderId = parentFolderId,
        fileSize = fileSize,
        overwrite = false,
        progressCallback = progressCallback
    )

    override suspend fun uploadFile(
        inputStream: InputStream,
        fileName: String,
        mimeType: String,
        parentFolderId: String?,
        fileSize: Long,
        overwrite: Boolean,
        progressCallback: ((TransferProgress) -> Unit)?
    ): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val parentPath = normalizeDropboxPath(parentFolderId)
                val filePath = if (parentPath.isEmpty()) "/$fileName" else "$parentPath/$fileName"
                val writeMode = if (overwrite) WriteMode.OVERWRITE else WriteMode.ADD

                // CLOUD-SOURCES 0.1 rule 4: >150 MiB uploads use 4 MiB upload sessions; smaller files
                // use a single uploadBuilder call without retrying an already-consumed stream.
                val request = DropboxUploadRequest(
                    filePath = filePath,
                    writeMode = writeMode,
                    fileSize = fileSize,
                    progressCallback = progressCallback
                )
                val metadata = uploadSessionHelper.upload(client.files(), request, inputStream)

                Timber.d("Successfully uploaded file: $filePath")
                CloudResult.Success(metadataToCloudFile(metadata, parentPath))
            } catch (e: UploadErrorException) {
                val isConflict = e.errorValue?.isPath == true && e.errorValue.pathValue.reason.isConflict
                if (isConflict) {
                    Timber.w("Dropbox upload conflict (file exists): $fileName")
                    CloudResult.Error(context.getString(R.string.error_reason_already_exists), e)
                } else {
                    Timber.e(e, "Failed to upload file: $fileName")
                    CloudResult.Error(context.getString(R.string.cloud_upload_failed), e)
                }
            } catch (e: UploadSessionFinishErrorException) {
                val isConflict = e.errorValue?.isPath == true && e.errorValue.pathValue.isConflict
                if (isConflict) {
                    Timber.w("Dropbox upload session conflict (file exists): $fileName")
                    CloudResult.Error(context.getString(R.string.error_reason_already_exists), e)
                } else {
                    Timber.e(e, "Failed to finish Dropbox upload session: $fileName")
                    CloudResult.Error(context.getString(R.string.cloud_upload_failed), e)
                }
            } catch (e: DbxException) {
                Timber.e(e, "Failed to upload file: $fileName")
                CloudResult.Error(context.getString(R.string.cloud_upload_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error uploading file")
                CloudResult.Error(context.getString(R.string.cloud_upload_failed), e)
            }
        }
    }

    override suspend fun updateFileContent(
        fileId: String,
        inputStream: InputStream,
        mimeType: String,
        fileSize: Long
    ): CloudResult<CloudFile> = withContext(Dispatchers.IO) {
        try {
            val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())
            // A Dropbox id is the file's path; a parsed location may double its leading slash.
            val address = if (fileId.startsWith("id:")) fileId else "/" + fileId.trimStart('/')
            val request = DropboxUploadRequest(
                filePath = address,
                writeMode = WriteMode.OVERWRITE,
                fileSize = fileSize,
                progressCallback = null
            )
            val metadata = uploadSessionHelper.upload(client.files(), request, inputStream)
            CloudResult.Success(metadataToCloudFile(metadata, address.substringBeforeLast('/', "")))
        } catch (e: DbxException) {
            Timber.e(e, "Failed to update file content: $fileId")
            CloudResult.Error(context.getString(R.string.cloud_upload_failed), e)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Unexpected error updating file content")
            CloudResult.Error(context.getString(R.string.cloud_upload_failed), e)
        }
    }

    override suspend fun createFolder(
        folderName: String,
        parentFolderId: String?
    ): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val parentPath = normalizeDropboxPath(parentFolderId)
                val folderPath = if (parentPath.isEmpty()) "/$folderName" else "$parentPath/$folderName"

                val metadata = withRetry("createFolder") {
                    client.files().createFolderV2(folderPath).metadata
                }

                Timber.d("Successfully created folder: $folderPath")
                CloudResult.Success(metadataToCloudFile(metadata, parentPath))
            } catch (e: CreateFolderErrorException) {
                Timber.e(e, "Failed to create folder: $folderName")
                CloudResult.Error(context.getString(R.string.cloud_create_folder_failed), e)
            } catch (e: DbxException) {
                Timber.e(e, "Failed to create folder: $folderName")
                CloudResult.Error(context.getString(R.string.cloud_create_folder_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error creating folder")
                CloudResult.Error(context.getString(R.string.cloud_create_folder_failed), e)
            }
        }
    }

    override suspend fun deleteFile(fileId: String): CloudResult<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                // Parse cloud:// path to extract Dropbox-relative path
                val rawPath = if (fileId.startsWith("cloud://dropbox")) {
                    pathAfterDropboxProvider(fileId)
                } else {
                    fileId
                }

                val dropboxPath = rawPath
                    .trimStart { it == '/' }
                    .let { if (it.isEmpty()) "" else "/$it" }

                Timber.d("DropboxClient.deleteFile DEBUG: fileId='$fileId', dropboxPath='$dropboxPath'")

                withRetry("deleteFile") {
                    client.files().deleteV2(dropboxPath)
                }

                Timber.d("Successfully deleted: $dropboxPath")
                CloudResult.Success(true)
            } catch (e: DbxException) {
                Timber.e(e, "Failed to delete: $fileId")
                CloudResult.Error(context.getString(R.string.error_delete_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error deleting file")
                CloudResult.Error(context.getString(R.string.error_delete_failed), e)
            }
        }
    }

    override suspend fun renameFile(fileId: String, newName: String): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                // Parse cloud:// path to extract Dropbox-relative path
                val rawPath = if (fileId.startsWith("cloud://dropbox")) {
                    pathAfterDropboxProvider(fileId)
                } else {
                    fileId
                }

                val fromPath = rawPath
                    .trimStart { it == '/' }
                    .let { if (it.isEmpty()) "" else "/$it" }

                val parentPath = fromPath.substringBeforeLast('/', "")
                val toPath = if (parentPath.isEmpty()) "/$newName" else "$parentPath/$newName"

                val metadata = withRetry("renameFile") {
                    client.files().moveV2(fromPath, toPath).metadata
                }

                Timber.d("Successfully renamed: $fromPath -> $toPath")
                CloudResult.Success(metadataToCloudFile(metadata, parentPath))
            } catch (e: DbxException) {
                Timber.e(e, "Failed to rename: $fileId")
                CloudResult.Error(context.getString(R.string.rename_failed_generic), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error renaming file")
                CloudResult.Error(context.getString(R.string.rename_failed_generic), e)
            }
        }
    }

    override suspend fun moveFile(fileId: String, newParentId: String): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val fileName = fileId.substringAfterLast('/')
                val newPath = if (newParentId.isEmpty()) "/$fileName" else "$newParentId/$fileName"

                val metadata = client.files().moveV2(fileId, newPath).metadata

                Timber.d("Successfully moved: $fileId -> $newPath")
                CloudResult.Success(metadataToCloudFile(metadata, newParentId))
            } catch (e: DbxException) {
                Timber.e(e, "Failed to move: $fileId")
                CloudResult.Error(context.getString(R.string.error_move_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error moving file")
                CloudResult.Error(context.getString(R.string.error_move_failed), e)
            }
        }
    }

    override suspend fun copyFile(
        fileId: String,
        newParentId: String,
        newName: String?
    ): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val fileName = newName ?: fileId.substringAfterLast('/')
                val newPath = if (newParentId.isEmpty()) "/$fileName" else "$newParentId/$fileName"

                val metadata = client.files().copyV2(fileId, newPath).metadata

                Timber.d("Successfully copied: $fileId -> $newPath")
                CloudResult.Success(metadataToCloudFile(metadata, newParentId))
            } catch (e: DbxException) {
                Timber.e(e, "Failed to copy: $fileId")
                CloudResult.Error(context.getString(R.string.error_copy_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error copying file")
                CloudResult.Error(context.getString(R.string.error_copy_failed), e)
            }
        }
    }

    override suspend fun searchFiles(
        query: String,
        mimeType: String?
    ): CloudResult<List<CloudFile>> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val result = client.files().searchV2(query)

                val cloudFiles = result.matches.mapNotNull { match: SearchMatchV2 ->
                    val metadata = match.metadata.metadataValue
                    if (metadata != null) {
                        val parentPath = metadata.pathDisplay?.substringBeforeLast('/', "") ?: ""
                        metadataToCloudFile(metadata, parentPath)
                    } else {
                        null
                    }
                }

                CloudResult.Success(cloudFiles)
            } catch (e: DbxException) {
                Timber.e(e, "Search failed: $query")
                CloudResult.Error(context.getString(R.string.cloud_search_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error during search")
                CloudResult.Error(context.getString(R.string.cloud_search_failed), e)
            }
        }
    }

    /** Streaming input - used by ExoPlayer's CloudDataSource for video/audio playback. */
    override suspend fun getFileInputStream(
        fileId: String,
        position: Long,
        length: Long
    ): CloudResult<InputStream> {
        return handingOffCloseable { handOff ->
            withContext(Dispatchers.IO) {
                try {
                    val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                    Timber.d("Dropbox.getFileInputStream: START - fileId='$fileId', position=$position, length=$length")

                    // Parse cloud:// path to extract Dropbox-relative path
                    val normalizedFileId = fileId.removePrefix("/")
                    val rawPath = if (normalizedFileId.startsWith("cloud://dropbox")) {
                        pathAfterDropboxProvider(normalizedFileId)
                    } else {
                        normalizedFileId
                    }

                    // Trim all leading slashes and ensure single leading slash
                    val trimmedPath = rawPath.trimStart { it == '/' }
                    val dropboxPath = if (trimmedPath.isEmpty()) "" else "/$trimmedPath"

                    Timber.d("Dropbox.getFileInputStream: dropboxPath='$dropboxPath'")

                    // The server serves the range: skip() on a network stream may move fewer bytes than asked.
                    val builder = client.files().downloadBuilder(dropboxPath)
                    when {
                        length > 0 -> builder.range(position, length)
                        position > 0 -> builder.range(position)
                    }
                    val downloader = builder.start()
                    val inputStream = try {
                        downloader.inputStream
                    } catch (e: Exception) {
                        downloader.close()
                        throw e
                    }

                    Timber.i("Dropbox.getFileInputStream: SUCCESS - Stream opened for '$dropboxPath'")
                    CloudResult.Success(handOff.track(inputStream))
                } catch (e: DbxException) {
                    Timber.e(e, "Dropbox.getFileInputStream: DbxException")
                    CloudResult.Error(downloadFailedMessage(), e)
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    Timber.e(e, "Dropbox.getFileInputStream: Exception")
                    CloudResult.Error(downloadFailedMessage(), e)
                }
            }
        }
    }

    override suspend fun getThumbnail(fileId: String, size: Int): CloudResult<InputStream> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val thumbnailSize = when {
                    size <= 64 -> ThumbnailSize.W64H64
                    size <= 128 -> ThumbnailSize.W128H128
                    size <= 256 -> ThumbnailSize.W256H256
                    size <= 480 -> ThumbnailSize.W480H320
                    size <= 640 -> ThumbnailSize.W640H480
                    size <= 960 -> ThumbnailSize.W960H640
                    size <= 1024 -> ThumbnailSize.W1024H768
                    else -> ThumbnailSize.W2048H1536
                }

                val downloader = client.files().getThumbnailBuilder(fileId)
                    .withFormat(ThumbnailFormat.JPEG)
                    .withSize(thumbnailSize)
                    .start()

                // Read thumbnail into byte array to return as InputStream
                val thumbnailBytes = downloader.use { it.inputStream.readBytes() }

                CloudResult.Success(ByteArrayInputStream(thumbnailBytes))
            } catch (e: DbxException) {
                Timber.e(e, "Failed to get thumbnail: $fileId")
                CloudResult.Error(context.getString(R.string.cloud_thumbnail_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error getting thumbnail")
                CloudResult.Error(context.getString(R.string.cloud_thumbnail_failed), e)
            }
        }
    }

    override suspend fun signOut(): CloudResult<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                val ended = session
                // Best-effort: offline or on an already-revoked token the local sign-out must still happen.
                try {
                    ended?.client?.auth()?.tokenRevoke()
                } catch (e: DbxException) {
                    Timber.w(e, "Dropbox token revoke failed; clearing local credentials anyway")
                }

                clearStoredCredentials(ended)

                synchronized(sessionLock) { if (session === ended) session = null }

                CloudResult.Success(true)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error during sign-out")
                CloudResult.Error(context.getString(R.string.cloud_sign_out_failed), e)
            }
        }
    }

    private fun metadataToCloudFile(metadata: Metadata, parentPath: String): CloudFile =
        DropboxClientUtils.metadataToCloudFile(metadata, parentPath)

    private fun guessMimeType(fileName: String): String? =
        DropboxClientUtils.guessMimeType(fileName)

    override suspend fun fileExists(fileName: String, parentId: String): CloudResult<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                val client = dbxClient ?: return@withContext CloudResult.Error(dropboxReauthRequiredMessage())

                val parentPath = normalizeDropboxPath(parentId)
                val filePath = if (parentPath.isEmpty()) "/$fileName" else "$parentPath/$fileName"

                try {
                    client.files().getMetadata(filePath)
                    CloudResult.Success(true)
                } catch (e: GetMetadataErrorException) {
                    if (e.errorValue.isPath && e.errorValue.pathValue.isNotFound) {
                        CloudResult.Success(false)
                    } else {
                        throw e
                    }
                }
            } catch (e: DbxException) {
                Timber.e(e, "Failed to check file existence: $fileName")
                CloudResult.Error(context.getString(R.string.cloud_check_failed), e)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Unexpected error checking file existence")
                CloudResult.Error(context.getString(R.string.cloud_check_failed), e)
            }
        }
    }
}
