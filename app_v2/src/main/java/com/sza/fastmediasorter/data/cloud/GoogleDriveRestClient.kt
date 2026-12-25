package com.sza.fastmediasorter.data.cloud

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.HttpTimeouts
import com.sza.fastmediasorter.core.network.applyTimeouts
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveCredentialsManager
import com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveHttpClient
import com.sza.fastmediasorter.data.local.db.PendingRevocationDao
import com.sza.fastmediasorter.data.local.db.PendingRevocationEntity
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Google Drive REST API v3 client. Auth: Credential Manager (GMS) + AppAuth browser fallback (Quest/XR).
 * https://developers.google.com/drive/api/v3/reference
 *
 * FMSAND-5674: the Hilt-injected instance is the default client and follows whichever account is live;
 * an instance built with a [boundAccount] answers for that account only and is the one a resource of
 * that account is read through.
 */
@Singleton
@Suppress("LongParameterList")
class GoogleDriveRestClient(
    private val context: Context,
    private val credentialsManager: GoogleDriveCredentialsManager,
    private val httpClient: GoogleDriveHttpClient,
    private val pendingRevocationDao: PendingRevocationDao,
    private val networkCredentialsRepository: NetworkCredentialsRepository,
    private val reachabilityGate: com.sza.fastmediasorter.core.network.NetworkReachabilityGate,
    private val lifecycleBootstrapper: dagger.Lazy<com.sza.fastmediasorter.data.network.lifecycle.NetworkLifecycleBootstrapper>,
    // S0200 Phase 04a - additive plumbing; consumed by Phase 04b token-source switchover.
    private val identityRepository: GoogleIdentityRepository,
    private val browserAuthManager: GoogleDriveBrowserAuthManager,
    private val scopePolicy: GoogleDriveScopePolicy,
    private val boundAccount: String?,
) : CloudStorageClient {

    /** Hilt entry point: the default client, bound to no account. */
    @Inject
    constructor(
        @ApplicationContext context: Context,
        credentialsManager: GoogleDriveCredentialsManager,
        httpClient: GoogleDriveHttpClient,
        pendingRevocationDao: PendingRevocationDao,
        networkCredentialsRepository: NetworkCredentialsRepository,
        reachabilityGate: com.sza.fastmediasorter.core.network.NetworkReachabilityGate,
        lifecycleBootstrapper: dagger.Lazy<com.sza.fastmediasorter.data.network.lifecycle.NetworkLifecycleBootstrapper>,
        identityRepository: GoogleIdentityRepository,
        browserAuthManager: GoogleDriveBrowserAuthManager,
        scopePolicy: GoogleDriveScopePolicy,
    ) : this(
        context,
        credentialsManager,
        httpClient,
        pendingRevocationDao,
        networkCredentialsRepository,
        reachabilityGate,
        lifecycleBootstrapper,
        identityRepository,
        browserAuthManager,
        scopePolicy,
        null
    )

    override val provider = CloudProvider.GOOGLE_DRIVE

    private val auth = GoogleDriveAuthCoordinator(
        context,
        httpClient,
        identityRepository,
        browserAuthManager,
        scopePolicy,
        boundAccount
    )

    @Volatile private var restoreBackedOff: Boolean = false

    override fun isAuthenticated(): Boolean = auth.isAuthenticated()

    fun getAccountEmail(): String? = auth.accountEmail

    fun setGmsOnlyMode(enabled: Boolean): Boolean {
        restoreBackedOff = false
        return auth.setGmsOnlyMode(enabled)
    }

    private fun googleDriveReauthRequiredMessage(): String =
        context.getString(R.string.cloud_auth_required, context.getString(R.string.google_drive))

    companion object {
        private const val DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
        private const val DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
        private const val GOOGLE_REVOKE_URL = "https://oauth2.googleapis.com/revoke"
        private const val MIME_TYPE_FOLDER = "application/vnd.google-apps.folder"
        private const val PAGE_SIZE = 100
        private const val MAX_LIST_PAGES = 100
        // 401-retry constants used by the streaming-input path; auth coordinator owns the same
        // values for its own retry loop.
        private const val TOKEN_MAX_RETRY_ATTEMPTS = 3
        private const val TOKEN_RETRY_DELAY_MS = 2000L
        private const val REVOKE_TIMEOUT_MS = 10_000
    }

    /** Try to restore client from stored credentials Attempts silent sign-in first, then falls back to stored credentials */
    /** S0195: trigger network lifecycle bootstrap on first Google Drive use. */
    suspend fun tryRestoreFromStorage(): Boolean {
        if (isAuthenticated()) {
            restoreBackedOff = false
            return true
        }
        if (restoreBackedOff && auth.isSilentSignInBackedOff()) {
            Timber.d("Google Drive auth restore skipped: signed-out backoff active")
            return false
        }
        lifecycleBootstrapper.get().ensureInitialized()
        reachabilityGate.requireAnyNetwork("Cloud-GDrive")

        // Try silent sign-in first so an active identity-domain account or a stored browser
        // credential blob can both recover without the caller having to know which backend owns it.
        val restored = if (silentSignIn() is AuthResult.Success) {
            true
        } else {
            credentialsManager.loadStoredCredentials()?.let { initialize(it) } == true
        }
        if (restored) {
            restoreBackedOff = false
        } else {
            restoreBackedOff = auth.isSilentSignInBackedOff()
            Timber.w("Failed to restore Google Drive authentication")
        }
        return restored
    }

    /**
     * Try to restore the Google Drive client for a specific account (identified by email).
     * Used for multi-account support when scanning cloud resources.
     *
     * FMSAND-5674: true only when the client ends up serving exactly [email]. A different live
     * account no longer counts as restored - that answer let a scan of one account run in another.
     *
     * @param email Account email (stored as credentialsId in ResourceEntity for cloud resources)
     * @return true if client successfully restored or already active for this account
     */
    suspend fun tryRestoreForAccount(email: String): Boolean {
        if (isAuthenticated() && auth.accountEmail.equals(email, ignoreCase = true)) return true

        val perAccountStored = credentialsManager.loadStoredCredentials(email)
        val restored = (perAccountStored != null && initialize(perAccountStored)) || when (boundAccount) {
            null -> tryRestoreFromStorage()
            else -> {
                // The identity half of tryRestoreFromStorage without its single-account credential
                // fallback, so a bound client never loads a credential stored for another account.
                lifecycleBootstrapper.get().ensureInitialized()
                reachabilityGate.requireAnyNetwork("Cloud-GDrive")
                silentSignIn() is AuthResult.Success
            }
        }
        return restored && auth.accountEmail.equals(email, ignoreCase = true)
    }

    override suspend fun authenticate(): AuthResult {
        restoreBackedOff = false
        return auth.authenticate(R.string.google_web_client_id)
    }

    private suspend fun silentSignIn(): AuthResult = auth.silentSignIn(R.string.google_web_client_id)

    /** Fresh Drive access token sourced from the active Google Drive auth backend. */
    private suspend fun currentAccessToken(): String? = auth.fetchAccessToken()

    override suspend fun initialize(credentialsJson: String): Boolean {
        restoreBackedOff = false
        return auth.initializeFromStored(credentialsJson, R.string.google_web_client_id)
    }

    override suspend fun testConnection(): CloudResult<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val url = URL("$DRIVE_API_BASE/about?fields=user")
                val response = makeAuthenticatedRequest(url, "GET", token)

                if (response.isSuccess) {
                    CloudResult.Success(true)
                } else {
                    val reason = classifyHttpError(context, response.httpCode)
                    CloudResult.Error(context.getString(R.string.google_drive_connection_test_failed, reason))
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Connection test failed")
                CloudResult.Error(
                    context.getString(
                        R.string.google_drive_connection_test_failed,
                        e.message ?: context.getString(R.string.error_reason_unknown)
                    ),
                    e
                )
            }
        }
    }

    override suspend fun listFiles(
        folderId: String?,
        pageToken: String?
    ): CloudResult<Pair<List<CloudFile>, String?>> {
        return withContext(Dispatchers.IO) {
            try {
                // Proactively refresh token if old
                auth.ensureTokenFresh(R.string.google_web_client_id)

                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val query = if (folderId != null) {
                    "'$folderId' in parents and trashed = false"
                } else {
                    "'root' in parents and trashed = false"
                }

                val encodedQuery = URLEncoder.encode(query, "UTF-8")
                val fields = URLEncoder.encode("nextPageToken, files(id, name, mimeType, size, modifiedTime, thumbnailLink, webViewLink)", "UTF-8")

                val urlString = buildString {
                    append("$DRIVE_API_BASE/files")
                    append("?q=$encodedQuery")
                    append("&pageSize=$PAGE_SIZE")
                    append("&fields=$fields")
                    append("&orderBy=folder,name")
                    if (pageToken != null) {
                        append("&pageToken=$pageToken")
                    }
                }

                val url = URL(urlString)
                val response = makeAuthenticatedRequest(url, "GET", token)

                if (response.isSuccess && response.data != null) {
                    val json = JSONObject(response.data)
                    val files = json.getJSONArray("files")
                    val cloudFiles = GoogleDriveRestClientUtils.parseItems(files, folderId ?: "root")

                    val nextToken: String? = json.optString("nextPageToken").takeIf { it.isNotEmpty() }

                    CloudResult.Success(cloudFiles to nextToken)
                } else {
                    CloudResult.Error(context.getString(R.string.cloud_list_files_failed))
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to list files")
                CloudResult.Error(context.getString(R.string.cloud_list_files_failed), e)
            }
        }
    }

    override suspend fun listFolders(parentFolderId: String?): CloudResult<List<CloudFile>> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val parentQuery = if (parentFolderId != null) {
                    "'$parentFolderId' in parents"
                } else {
                    "'root' in parents"
                }

                val query = "$parentQuery and mimeType = '$MIME_TYPE_FOLDER' and trashed = false"
                val encodedQuery = URLEncoder.encode(query, "UTF-8")
                val fields = URLEncoder.encode("nextPageToken, files(id, name, mimeType, modifiedTime)", "UTF-8")

                val allFolders = mutableListOf<CloudFile>()
                var nextPageToken: String? = null
                var pageCount = 0
                do {
                    ensureActive()
                    val urlString = buildString {
                        append("$DRIVE_API_BASE/files?q=$encodedQuery&pageSize=$PAGE_SIZE&fields=$fields&orderBy=name")
                        if (!nextPageToken.isNullOrEmpty()) {
                            append("&pageToken=${URLEncoder.encode(nextPageToken, "UTF-8")}")
                        }
                    }
                    val response = makeAuthenticatedRequest(URL(urlString), "GET", token)
                    if (!response.isSuccess || response.data == null) {
                        return@withContext CloudResult.Error(context.getString(R.string.cloud_list_folders_failed))
                    }
                    val json = JSONObject(response.data)
                    val files = json.getJSONArray("files")
                    allFolders += GoogleDriveRestClientUtils.parseItems(files, parentFolderId ?: "root")
                        .filter { it.isFolder }
                    nextPageToken = json.optString("nextPageToken").takeIf { it.isNotEmpty() }
                    pageCount++
                } while (nextPageToken != null && pageCount < MAX_LIST_PAGES)

                CloudResult.Success(allFolders)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to list folders")
                CloudResult.Error(context.getString(R.string.cloud_list_folders_failed), e)
            }
        }
    }

    override suspend fun getFileMetadata(fileId: String): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                // Strip cloud:// prefix if present
                val actualFileId = if (fileId.startsWith("cloud://google_drive/")) {
                    fileId.substringAfter("cloud://google_drive/")
                } else {
                    fileId
                }

                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val fields = URLEncoder.encode("id, name, mimeType, size, modifiedTime, thumbnailLink, webViewLink, parents", "UTF-8")
                val url = URL("$DRIVE_API_BASE/files/$actualFileId?fields=$fields")
                val response = makeAuthenticatedRequest(url, "GET", token)

                if (response.isSuccess && response.data != null) {
                    val json = JSONObject(response.data)
                    val parents = json.optJSONArray("parents")
                    val parentId = if (parents != null && parents.length() > 0) {
                        parents.getString(0)
                    } else {
                        "root"
                    }
                    CloudResult.Success(GoogleDriveRestClientUtils.parseItem(json, parentId))
                } else {
                    CloudResult.Error(
                        context.getString(R.string.cloud_metadata_failed),
                        isNotFound = response.httpCode == HTTP_CODE_NOT_FOUND
                    )
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to get file metadata")
                CloudResult.Error(context.getString(R.string.cloud_metadata_failed), e)
            }
        }
    }

    /** Resolve [fileName] to its Drive ID by searching [parentFolderId]. */
    private suspend fun resolveFileIdFromName(fileName: String, parentFolderId: String?): CloudResult<String> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val parentQuery = if (parentFolderId != null && parentFolderId != "root") {
                    "'$parentFolderId' in parents"
                } else {
                    "'root' in parents"
                }

                // Escape backslash and single quote per Drive API query language spec
                val escapedFileName = fileName.replace("\\", "\\\\").replace("'", "\\'")
                val query = "$parentQuery and name = '$escapedFileName' and trashed = false"
                val encodedQuery = URLEncoder.encode(query, "UTF-8")
                val fields = URLEncoder.encode("files(id)", "UTF-8")

                val urlString = "$DRIVE_API_BASE/files?q=$encodedQuery&pageSize=1&fields=$fields"
                val url = URL(urlString)
                val response = makeAuthenticatedRequest(url, "GET", token)

                if (response.isSuccess && response.data != null) {
                    val json = JSONObject(response.data)
                    val files = json.getJSONArray("files")
                    if (files.length() > 0) {
                        val fileId = files.getJSONObject(0).getString("id")
                        CloudResult.Success(fileId)
                    } else {
                        CloudResult.Error(context.getString(R.string.error_reason_not_found))
                    }
                } else {
                    CloudResult.Error(context.getString(R.string.cloud_search_failed))
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to resolve file ID from name: $fileName")
                CloudResult.Error(context.getString(R.string.cloud_search_failed), e)
            }
        }
    }

    /** Resolve a Drive ID from raw input which may be: actual ID; "folderId/filename"; bare filename (root); or "cloud://google_drive/..." path. */
    private suspend fun parseAndResolveFileId(fileId: String): String? {
        // Strip cloud:// prefix if present and extract parts
        val actualInput = if (fileId.startsWith("cloud://google_drive/")) {
            fileId.substringAfter("cloud://google_drive/")
        } else {
            fileId
        }

        // Check if it contains folder/filename format
        val (potentialFolderId, potentialFilename) = if (actualInput.contains('/')) {
            val parts = actualInput.split('/', limit = 2)
            parts[0] to parts.getOrNull(1)
        } else {
            null to actualInput
        }

        // If we have a folder/filename split
        if (potentialFolderId != null && potentialFilename != null) {
            // Handle empty folder ID as root
            val targetFolderId = if (potentialFolderId.isEmpty()) {
                "root"
            } else {
                resolveFolderId(potentialFolderId) ?: potentialFolderId
            }

            // Check if first part looks like a Google Drive ID
            if (potentialFolderId.isEmpty() || (targetFolderId.length > 25 && targetFolderId.matches(Regex("^[a-zA-Z0-9_-]+$")))) {
                // Try to resolve the filename in this folder
                val resolveResult = resolveFileIdFromName(potentialFilename, targetFolderId)
                return when (resolveResult) {
                    is CloudResult.Success -> resolveResult.data
                    is CloudResult.Error -> {
                        Timber.w("Could not resolve '$potentialFilename' in folder '$targetFolderId': ${resolveResult.message}")
                        null
                    }
                }
            }
        }

        // If it looks like a Google Drive ID (long alphanumeric + special chars), use it directly
        // Google Drive IDs are typically 30+ characters with alphanumeric and _ - chars
        if (actualInput.length > 25 && actualInput.matches(Regex("^[a-zA-Z0-9_-]+$"))) {
            return actualInput
        }

        // Otherwise, it might be just a filename - try to resolve it in root
        val resolveResult = resolveFileIdFromName(actualInput, "root")
        return when (resolveResult) {
            is CloudResult.Success -> resolveResult.data
            is CloudResult.Error -> {
                Timber.w("Could not resolve '$actualInput' to file ID: ${resolveResult.message}")
                // Return the input as-is and let the API call fail with a proper error
                actualInput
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
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                // Resolve fileId (may be filename, folderId/filename, or actual ID)
                val actualFileId = parseAndResolveFileId(fileId)
                if (actualFileId == null) {
                    return@withContext CloudResult.Error(context.getString(R.string.error_reason_not_found))
                }

                // Get metadata first so virtual Workspace docs are refused instead of downloaded as blobs.
                val metadataResult = getFileMetadata(actualFileId)
                if (metadataResult is CloudResult.Success &&
                    GoogleDriveRestClientUtils.isVirtualWorkspaceDocument(metadataResult.data.mimeType)
                ) {
                    Timber.w("Refusing binary download of virtual Google Workspace document: $actualFileId")
                    return@withContext CloudResult.Error(context.getString(R.string.error_network_unsupported))
                }
                val size = if (metadataResult is CloudResult.Success) {
                    metadataResult.data.size
                } else {
                    0L
                }

                // Download file content
                val url = URL("$DRIVE_API_BASE/files/$actualFileId?alt=media")
                val connection = url.openConnection() as HttpURLConnection
                connection.applyTimeouts(HttpTimeouts.STREAM_READ_MS)
                connection.requestMethod = "GET"
                connection.setRequestProperty("Authorization", "Bearer $token")

                try {
                    val inputStream = BufferedInputStream(connection.inputStream)
                    val buffer = ByteArray(65536) // 64KB buffer for better network throughput
                    var bytesRead: Int
                    var totalBytes = 0L

                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        ensureActive()
                        outputStream.write(buffer, 0, bytesRead)
                        totalBytes += bytesRead
                        progressCallback?.invoke(TransferProgress(totalBytes, size))
                    }

                    outputStream.flush()
                    CloudResult.Success(true)
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to download file")
                CloudResult.Error(
                    context.getString(
                        R.string.download_failed,
                        e.message ?: context.getString(R.string.error_reason_unknown)
                    ),
                    e
                )
            }
        }
    }

    // Helper to resolve folder name to ID if needed.
    private suspend fun resolveFolderId(idOrName: String?): String? {
        // Handle null, empty, or "root" as root folder so "root" is not created as a literal folder.
        if (idOrName.isNullOrEmpty() || idOrName == "root") return null

        // Google Drive IDs are typically long (33+ chars). Names like "test_media" are short.
        if (idOrName.length < 25 && !idOrName.startsWith("cloud://")) {
            val result = ensureFolderExists(idOrName)
            if (result is CloudResult.Success) {
                return result.data.id
            }
        }
        return idOrName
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
    ): CloudResult<CloudFile> = withContext(Dispatchers.IO) {
        try {
            val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())
            val resolvedParentId = resolveFolderId(parentFolderId)
            if (!overwrite) {
                when (val existsResult = fileExists(fileName, resolvedParentId ?: "root")) {
                    // S5196: an unanswered check refuses too - Drive would store a second file of that name.
                    is CloudResult.Error -> return@withContext existsResult
                    is CloudResult.Success -> if (existsResult.data) {
                        return@withContext CloudResult.Error(context.getString(R.string.error_reason_already_exists))
                    }
                }
            }
            val target = com.sza.fastmediasorter.data.cloud.helpers.DriveUploadTarget(
                fileName = fileName,
                mimeType = mimeType,
                parentFolderId = resolvedParentId,
                fileSize = fileSize
            )
            val json = com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveUploadRouter.upload(
                DRIVE_UPLOAD_BASE, token, target, inputStream, progressCallback
            ) ?: return@withContext CloudResult.Error(context.getString(R.string.cloud_upload_failed))
            val parents = json.optJSONArray("parents")
            val parentId = if (parents != null && parents.length() > 0) parents.getString(0) else "root"
            CloudResult.Success(GoogleDriveRestClientUtils.parseItem(json, parentId))
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to upload file")
            CloudResult.Error(context.getString(R.string.cloud_upload_failed), e)
        }
    }

    override suspend fun updateFileContent(
        fileId: String,
        inputStream: InputStream,
        mimeType: String,
        fileSize: Long
    ): CloudResult<CloudFile> = withContext(Dispatchers.IO) {
        try {
            val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())
            val session = com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveResumableUploader.initiate(
                uploadBase = DRIVE_UPLOAD_BASE,
                token = token,
                metadata = JSONObject(),
                size = fileSize,
                mimeType = mimeType,
                existingFileId = fileId
            )
            val json = com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveResumableUploader.upload(
                sessionUri = session,
                token = token,
                source = inputStream,
                size = fileSize
            )
            val parents = json.optJSONArray("parents")
            val parentId = if (parents != null && parents.length() > 0) parents.getString(0) else "root"
            CloudResult.Success(GoogleDriveRestClientUtils.parseItem(json, parentId))
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to update file content")
            CloudResult.Error(context.getString(R.string.cloud_upload_failed), e)
        }
    }

    override suspend fun createFolder(
        folderName: String,
        parentFolderId: String?
    ): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val resolvedParentId = resolveFolderId(parentFolderId)

                val requestBody = JSONObject().apply {
                    put("name", folderName)
                    put("mimeType", MIME_TYPE_FOLDER)
                    if (resolvedParentId != null) {
                        put("parents", JSONArray().put(resolvedParentId))
                    }
                }.toString()

                val url = URL(DRIVE_API_BASE + "/files")
                val response = makeAuthenticatedRequest(url, "POST", token, requestBody)

                if (response.isSuccess && response.data != null) {
                    val json = JSONObject(response.data)
                    val parents = json.optJSONArray("parents")
                    val parentId = if (parents != null && parents.length() > 0) {
                        parents.getString(0)
                    } else {
                        "root"
                    }
                    CloudResult.Success(GoogleDriveRestClientUtils.parseItem(json, parentId))
                } else {
                    CloudResult.Error(context.getString(R.string.cloud_create_folder_failed))
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to create folder")
                CloudResult.Error(context.getString(R.string.cloud_create_folder_failed), e)
            }
        }
    }

    override suspend fun deleteFile(fileId: String): CloudResult<Boolean> =
        deleteFileInternal(fileId, permanent = false)

    override suspend fun deleteFilePermanently(fileId: String): CloudResult<Boolean> =
        deleteFileInternal(fileId, permanent = true)

    private suspend fun deleteFileInternal(fileId: String, permanent: Boolean): CloudResult<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                // Resolve fileId (may be filename, folderId/filename, or actual ID)
                val actualFileId = parseAndResolveFileId(fileId)
                if (actualFileId == null) {
                    return@withContext CloudResult.Error(context.getString(R.string.error_reason_not_found))
                }

                val url = URL("$DRIVE_API_BASE/files/$actualFileId")
                val response = if (permanent) {
                    makeAuthenticatedRequest(url, "DELETE", token)
                } else {
                    // CLOUD-SOURCES 0.1 rule 4: default delete moves to recoverable Drive Trash.
                    val trashBody = JSONObject().put("trashed", true).toString()
                    makeAuthenticatedRequest(url, "PATCH", token, trashBody)
                }

                if (response.isSuccess) {
                    CloudResult.Success(true)
                } else {
                    val msg = mappedDriveError(context, response.httpCode)
                        ?: context.getString(R.string.error_delete_failed)
                    CloudResult.Error(msg)
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to delete file")
                CloudResult.Error(context.getString(R.string.error_delete_failed), e)
            }
        }
    }

    override suspend fun renameFile(fileId: String, newName: String): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val requestBody = JSONObject().apply {
                    put("name", newName)
                }.toString()

                // Resolve fileId (may be filename, folderId/filename, or actual ID)
                val actualFileId = parseAndResolveFileId(fileId)
                if (actualFileId == null) {
                    return@withContext CloudResult.Error(context.getString(R.string.error_reason_not_found))
                }

                val url = URL("$DRIVE_API_BASE/files/$actualFileId")
                val response = makeAuthenticatedRequest(url, "PATCH", token, requestBody)

                if (response.isSuccess && response.data != null) {
                    val json = JSONObject(response.data)
                    val parents = json.optJSONArray("parents")
                    val parentId = if (parents != null && parents.length() > 0) {
                        parents.getString(0)
                    } else {
                        "root"
                    }
                    CloudResult.Success(GoogleDriveRestClientUtils.parseItem(json, parentId))
                } else {
                    val msg = mappedDriveError(context, response.httpCode)
                        ?: context.getString(R.string.rename_failed_generic)
                    CloudResult.Error(msg)
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to rename file")
                CloudResult.Error(context.getString(R.string.rename_failed_generic), e)
            }
        }
    }

    override suspend fun moveFile(fileId: String, newParentId: String): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val metadataResult = getFileMetadata(fileId)
                val metadata = when (metadataResult) {
                    is CloudResult.Success -> metadataResult.data
                    is CloudResult.Error -> return@withContext CloudResult.Error(metadataResult.message, metadataResult.cause)
                }

                // Get current parent from path (simplified)
                val currentParentId = metadata.path.substringBeforeLast("/")

                val fields = URLEncoder.encode("id, name, mimeType, size, modifiedTime, parents", "UTF-8")
                val actualFileId = parseAndResolveFileId(fileId)
                    ?: return@withContext CloudResult.Error(context.getString(R.string.error_reason_not_found))

                val urlString = buildString {
                    append("$DRIVE_API_BASE/files/$actualFileId")
                    append("?addParents=$newParentId")
                    if (currentParentId.isNotEmpty() && currentParentId != "root") {
                        append("&removeParents=$currentParentId")
                    }
                    append("&fields=$fields")
                }

                val url = URL(urlString)
                val response = makeAuthenticatedRequest(url, "PATCH", token)

                if (response.isSuccess && response.data != null) {
                    val json = JSONObject(response.data)
                    CloudResult.Success(GoogleDriveRestClientUtils.parseItem(json, newParentId))
                } else {
                    val msg = mappedDriveError(context, response.httpCode)
                        ?: context.getString(R.string.error_move_failed)
                    CloudResult.Error(msg)
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to move file")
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
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val requestBody = JSONObject().apply {
                    put("parents", JSONArray().put(newParentId))
                    if (newName != null) {
                        put("name", newName)
                    }
                }.toString()

                val actualFileId = parseAndResolveFileId(fileId)
                    ?: return@withContext CloudResult.Error(context.getString(R.string.error_reason_not_found))

                val url = URL("$DRIVE_API_BASE/files/$actualFileId/copy")
                val response = makeAuthenticatedRequest(url, "POST", token, requestBody)

                if (response.isSuccess && response.data != null) {
                    val json = JSONObject(response.data)
                    CloudResult.Success(GoogleDriveRestClientUtils.parseItem(json, newParentId))
                } else {
                    val msg = mappedDriveError(context, response.httpCode)
                        ?: context.getString(R.string.error_copy_failed)
                    CloudResult.Error(msg)
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to copy file")
                CloudResult.Error(context.getString(R.string.error_copy_failed), e)
            }
        }
    }

    override suspend fun fileExists(fileName: String, parentId: String): CloudResult<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                // Escape backslash and single quote per Drive API query language spec
                val escapedFileName = fileName.replace("\\", "\\\\").replace("'", "\\'")
                // A parent named by nothing is the root, as in resolveFileIdFromName.
                val escapedParent = parentId.ifBlank { "root" }.replace("\\", "\\\\").replace("'", "\\'")
                val query = "name = '$escapedFileName' and '$escapedParent' in parents and trashed = false"
                val encodedQuery = URLEncoder.encode(query, "UTF-8")
                val fields = URLEncoder.encode("files(id)", "UTF-8")

                val urlString = "$DRIVE_API_BASE/files?q=$encodedQuery&pageSize=1&fields=$fields"

                val url = URL(urlString)
                val response = makeAuthenticatedRequest(url, "GET", token)

                when {
                    response.isSuccess && response.data != null -> {
                        val files = JSONObject(response.data).getJSONArray("files")
                        CloudResult.Success(files.length() > 0)
                    }
                    // Drive answers 404 for a parent it does not have, so nothing exists inside it.
                    response.httpCode == HTTP_CODE_NOT_FOUND -> CloudResult.Success(false)
                    else -> CloudResult.Error(context.getString(R.string.cloud_check_failed))
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to check file existence")
                CloudResult.Error(context.getString(R.string.cloud_check_failed), e)
            }
        }
    }

    override suspend fun searchFiles(query: String, mimeType: String?): CloudResult<List<CloudFile>> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val searchQuery = buildString {
                    append("name contains '$query' and trashed = false")
                    if (mimeType != null) {
                        append(" and mimeType = '$mimeType'")
                    }
                }

                val encodedQuery = URLEncoder.encode(searchQuery, "UTF-8")
                val fields = URLEncoder.encode("files(id, name, mimeType, size, modifiedTime, thumbnailLink, parents)", "UTF-8")
                val urlString = "$DRIVE_API_BASE/files?q=$encodedQuery&pageSize=$PAGE_SIZE&fields=$fields"

                val url = URL(urlString)
                val response = makeAuthenticatedRequest(url, "GET", token)

                if (response.isSuccess && response.data != null) {
                    val json = JSONObject(response.data)
                    val files = json.getJSONArray("files")
                    val cloudFiles = GoogleDriveRestClientUtils.parseItems(files, "search")
                    CloudResult.Success(cloudFiles)
                } else {
                    CloudResult.Error(context.getString(R.string.cloud_search_failed))
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Search failed")
                CloudResult.Error(context.getString(R.string.cloud_search_failed), e)
            }
        }
    }

    /**
     * Find folder by exact name match in parent folder.
     * Returns the folder's CloudFile if found, null if not found.
     *
     * @param folderName Exact name of the folder to find
     * @param parentFolderId Parent folder ID to search in (null for root)
     * @return CloudResult with CloudFile if found, null if not found
     */
    suspend fun findFolderByName(folderName: String, parentFolderId: String? = null): CloudResult<CloudFile?> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                val parentQuery = if (parentFolderId != null && parentFolderId != "root") {
                    "'$parentFolderId' in parents"
                } else {
                    "'root' in parents"
                }

                val query = "$parentQuery and name = '$folderName' and mimeType = '$MIME_TYPE_FOLDER' and trashed = false"
                val encodedQuery = URLEncoder.encode(query, "UTF-8")
                val fields = URLEncoder.encode("files(id, name, mimeType, modifiedTime, parents)", "UTF-8")

                val urlString = "$DRIVE_API_BASE/files?q=$encodedQuery&pageSize=1&fields=$fields"

                val url = URL(urlString)
                val response = makeAuthenticatedRequest(url, "GET", token)

                if (response.isSuccess && response.data != null) {
                    val json = JSONObject(response.data)
                    val files = json.getJSONArray("files")
                    if (files.length() > 0) {
                        val folder = GoogleDriveRestClientUtils.parseItem(
                            files.getJSONObject(0),
                            parentFolderId ?: "root"
                        )
                        CloudResult.Success(folder)
                    } else {
                        CloudResult.Success(null) // Not found
                    }
                } else {
                    CloudResult.Error(context.getString(R.string.cloud_search_failed))
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to find folder: $folderName")
                CloudResult.Error(context.getString(R.string.cloud_search_failed), e)
            }
        }
    }

    /**
     * S1565: write [content] as the one persistent file named [fileName] inside [parentFolderId],
     * replacing whatever file of that exact name was there.
     *
     * Composed from the verbs this class already owns rather than a second upload implementation:
     * S1361 replaced the buffered upload with a streaming one inside [uploadFile], and a private
     * path here would not inherit it. The previous file is deleted only after the new one uploaded,
     * so a failed upload leaves the old persistent file intact.
     */
    suspend fun uploadReplacingByName(
        fileName: String,
        parentFolderId: String,
        mimeType: String,
        content: ByteArray
    ): CloudResult<CloudFile> {
        val previousId = (resolveFileIdFromName(fileName, parentFolderId) as? CloudResult.Success)?.data
        val uploaded = uploadFile(
            inputStream = content.inputStream(),
            fileName = fileName,
            mimeType = mimeType,
            parentFolderId = parentFolderId,
            fileSize = content.size.toLong(),
            overwrite = true
        )
        if (uploaded is CloudResult.Success && previousId != null && previousId != uploaded.data.id) {
            deleteFile(previousId)
        }
        return uploaded
    }

    /**
     * S1565: read the persistent file named [fileName] from [parentFolderId].
     *
     * A missing file is `Success(null)`, not an error - the caller reports "nothing stored yet" and
     * leaves local data alone, which strategic §5.2 requires.
     */
    suspend fun downloadByName(fileName: String, parentFolderId: String): CloudResult<ByteArray?> {
        val resolved = resolveFileIdFromName(fileName, parentFolderId)
        if (resolved !is CloudResult.Success) return CloudResult.Success(null)
        val sink = ByteArrayOutputStream()
        return when (val downloaded = downloadFile(resolved.data, sink)) {
            is CloudResult.Success -> CloudResult.Success(sink.toByteArray())
            is CloudResult.Error -> downloaded
        }
    }

    /** Find [folderName] or create it under [parentFolderId] (null = root). Used by integration tests / automation. */
    suspend fun ensureFolderExists(folderName: String, parentFolderId: String? = null): CloudResult<CloudFile> {
        return withContext(Dispatchers.IO) {
            try {
                // First, try to find existing folder
                val findResult = findFolderByName(folderName, parentFolderId)

                when (findResult) {
                    is CloudResult.Success -> {
                        if (findResult.data != null) {
                            // Folder found
                            CloudResult.Success(findResult.data)
                        } else {
                            // Folder not found, create it
                            val createResult = createFolder(folderName, parentFolderId)
                            when (createResult) {
                                is CloudResult.Success -> {
                                    createResult
                                }
                                is CloudResult.Error -> {
                                    Timber.e("ensureFolderExists: Failed to create folder: ${createResult.message}")
                                    createResult
                                }
                            }
                        }
                    }
                    is CloudResult.Error -> {
                        Timber.e("ensureFolderExists: Search failed: ${findResult.message}")
                        findResult
                    }
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "ensureFolderExists failed")
                CloudResult.Error(context.getString(R.string.cloud_create_folder_failed), e)
            }
        }
    }

    override suspend fun getThumbnail(fileId: String, size: Int): CloudResult<InputStream> {
        return withContext(Dispatchers.IO) {
            try {
                val token = currentAccessToken() ?: return@withContext CloudResult.Error(googleDriveReauthRequiredMessage())

                // Get thumbnail link from metadata
                val metadataResult = getFileMetadata(fileId)
                if (metadataResult !is CloudResult.Success) {
                    // Surface a preview-specific message because metadata lookup is internal to thumbnail loading.
                    return@withContext CloudResult.Error(context.getString(R.string.cloud_thumbnail_failed))
                }

                val thumbnailLink = metadataResult.data.thumbnailUrl
                if (thumbnailLink.isNullOrEmpty()) {
                    if (!GoogleDriveRestClientUtils.shouldDownloadContentAsThumbnail(metadataResult.data)) {
                        return@withContext CloudResult.Error(context.getString(R.string.cloud_thumbnail_failed))
                    }
                    return@withContext httpClient.downloadFileAsStream(fileId, DRIVE_API_BASE, token)
                }

                // Download thumbnail
                val url = URL(thumbnailLink)
                val connection = url.openConnection() as HttpURLConnection
                connection.applyTimeouts()
                connection.requestMethod = "GET"
                connection.setRequestProperty("Authorization", "Bearer $token")

                try {
                    val responseCode = connection.responseCode
                    if (responseCode in 200..299) {
                        val bytes = connection.inputStream.readBytes()
                        CloudResult.Success(bytes.inputStream())
                    } else {
                        val error = connection.errorStream?.bufferedReader()?.use { it.readText() } ?: "Unknown error"
                        Timber.e("getThumbnail: HTTP $responseCode - $error")
                        CloudResult.Error(context.getString(R.string.cloud_thumbnail_failed))
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to get thumbnail")
                CloudResult.Error(context.getString(R.string.cloud_thumbnail_failed), e)
            }
        }
    }

    override suspend fun signOut(): CloudResult<Boolean> {
        // Capture token before clearing - revoke call happens off-Main
        val tokenToRevoke = auth.captureToken()

        // S0200 Phase 04b: delegate primary-account sign-out to identity domain.
        // The repository revokes its own cached state and emits Unbound to observers.
        var signOutError: CloudResult.Error? = null
        try {
            identityRepository.signOutPrimary()
            auth.clearAuth()
            restoreBackedOff = false
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to sign out")
            signOutError = CloudResult.Error(context.getString(R.string.cloud_sign_out_failed), e)
        }
        if (signOutError != null) return signOutError!!

        // Server-side revocation - performed on IO after local state is cleared
        if (tokenToRevoke != null) {
            withContext(Dispatchers.IO) {
                try {
                    val url = URL(GOOGLE_REVOKE_URL)
                    val conn = url.openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    conn.connectTimeout = REVOKE_TIMEOUT_MS
                    conn.readTimeout = REVOKE_TIMEOUT_MS
                    conn.doOutput = true
                    val code = try {
                        conn.outputStream.bufferedWriter().use { writer ->
                            writer.write("token=${URLEncoder.encode(tokenToRevoke, "UTF-8")}")
                        }
                        conn.responseCode
                    } finally {
                        conn.disconnect()
                    }
                    if (code == 200 || code == 400) {
                        Timber.i("GoogleDriveRestClient: token revoked (HTTP $code)")
                    } else {
                        Timber.w("GoogleDriveRestClient: revoke returned HTTP $code - queuing for retry")
                        pendingRevocationDao.insert(
                            PendingRevocationEntity(
                                provider = "google",
                                token = tokenToRevoke,
                                revokeUrl = GOOGLE_REVOKE_URL
                            )
                        )
                    }
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    Timber.w(e, "GoogleDriveRestClient: revoke network error - queuing for retry")
                    pendingRevocationDao.insert(
                        PendingRevocationEntity(
                            provider = "google",
                            token = tokenToRevoke,
                            revokeUrl = GOOGLE_REVOKE_URL
                        )
                    )
                }
            }
        }

        return CloudResult.Success(true)
    }

    /** Range-supported InputStream for ExoPlayer streaming. [length]=-1 reads the rest. */
    override suspend fun getFileInputStream(
        fileId: String,
        position: Long,
        length: Long
    ): CloudResult<InputStream> {
        return getFileInputStreamInternal(fileId, position, length, retryCount = 0)
    }

    // Internal implementation with retry support
    private suspend fun getFileInputStreamInternal(
        fileId: String,
        position: Long,
        length: Long,
        retryCount: Int
    ): CloudResult<InputStream> {
        // S0200 Phase 04b: token sourced via identity domain (no GoogleSignIn.getLastSignedInAccount).
        val token = currentAccessToken()
        if (token == null) {
            Timber.e("getFileInputStream: No primary account / silent refresh failed")
            return CloudResult.Error(googleDriveReauthRequiredMessage())
        }

        val result = httpClient.getFileInputStream(fileId, DRIVE_API_BASE, token, position, length)

        // Handle 401 Unauthorized - Token expired
        if (result is GoogleDriveHttpClient.StreamResult.Error && result.httpCode == 401 && retryCount < TOKEN_MAX_RETRY_ATTEMPTS) {
            Timber.w("getFileInputStream: Received 401 Unauthorized (attempt ${retryCount + 1}/$TOKEN_MAX_RETRY_ATTEMPTS). Attempting silent sign-in and retry...")

            // Delay before retry
            if (retryCount > 0) {
                delay(TOKEN_RETRY_DELAY_MS)
            }

            val authResult = silentSignIn()
            if (authResult is AuthResult.Success) {
                Timber.i("getFileInputStream: Silent sign-in successful. Retrying request (attempt ${retryCount + 2})...")
                return getFileInputStreamInternal(fileId, position, length, retryCount + 1)
            }

            // If not last retry, try again
            if (retryCount < TOKEN_MAX_RETRY_ATTEMPTS - 1) {
                delay(TOKEN_RETRY_DELAY_MS)
                return getFileInputStreamInternal(fileId, position, length, retryCount + 1)
            }

            Timber.e("getFileInputStream: All retry attempts exhausted ($TOKEN_MAX_RETRY_ATTEMPTS attempts). Returning error.")
            return CloudResult.Error(googleDriveReauthRequiredMessage())
        }

        return when (result) {
            is GoogleDriveHttpClient.StreamResult.Success -> {
                CloudResult.Success(result.stream)
            }
            is GoogleDriveHttpClient.StreamResult.Error -> {
                Timber.e("getFileInputStream: ${result.message}")
                CloudResult.Error(result.message)
            }
        }
    }

    private suspend fun makeAuthenticatedRequest(
        url: URL,
        method: String,
        token: String,
        body: String? = null,
        retryCount: Int = 0
    ): GoogleDriveHttpClient.ApiResponse =
        auth.makeAuthenticatedRequest(url, method, token, R.string.google_web_client_id, body, retryCount)
}

private const val HTTP_CODE_UNAUTHORIZED = 401
private const val HTTP_CODE_FORBIDDEN = 403
private const val HTTP_CODE_NOT_FOUND = 404
private const val HTTP_CODE_CONFLICT = 409
private const val HTTP_CODE_TOO_MANY_REQUESTS = 429
private const val HTTP_CODE_INSUFFICIENT_STORAGE = 507
private const val HTTP_CODE_SERVER_MIN = 500
private const val HTTP_CODE_SERVER_MAX = 599

private fun mappedDriveError(context: Context, httpCode: Int?): String? = when (httpCode) {
    HTTP_CODE_UNAUTHORIZED,
    HTTP_CODE_FORBIDDEN,
    HTTP_CODE_NOT_FOUND,
    HTTP_CODE_CONFLICT,
    HTTP_CODE_TOO_MANY_REQUESTS,
    HTTP_CODE_INSUFFICIENT_STORAGE -> classifyHttpError(context, httpCode)
    else -> null
}

private fun classifyHttpError(context: Context, httpCode: Int?): String = when {
    httpCode == HTTP_CODE_UNAUTHORIZED ->
        context.getString(R.string.cloud_auth_required, context.getString(R.string.google_drive))
    httpCode == HTTP_CODE_FORBIDDEN -> context.getString(R.string.error_reason_permission)
    httpCode == HTTP_CODE_NOT_FOUND -> context.getString(R.string.error_reason_not_found)
    httpCode == HTTP_CODE_CONFLICT -> context.getString(R.string.error_reason_already_exists)
    httpCode == HTTP_CODE_TOO_MANY_REQUESTS -> context.getString(R.string.error_reason_timeout)
    httpCode == HTTP_CODE_INSUFFICIENT_STORAGE -> context.getString(R.string.error_reason_disk_space)
    httpCode != null && httpCode in HTTP_CODE_SERVER_MIN..HTTP_CODE_SERVER_MAX ->
        context.getString(R.string.error_reason_network)
    else -> context.getString(R.string.error_reason_unknown)
}
