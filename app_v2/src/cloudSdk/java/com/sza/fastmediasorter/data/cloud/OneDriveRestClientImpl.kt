package com.sza.fastmediasorter.data.cloud

import android.app.Activity
import android.content.Context
import android.database.SQLException
import android.net.Uri
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.network.HttpTimeouts
import com.sza.fastmediasorter.core.network.applyTimeouts
import com.sza.fastmediasorter.core.util.handingOffCloseable
import com.sza.fastmediasorter.data.local.db.PendingRevocationDao
import com.sza.fastmediasorter.data.local.db.PendingRevocationEntity
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * OneDrive provider via Microsoft Graph REST API v1.0 (MSAL 6.0.1).
 *
 * S0403: lives in `src/cloudSdk` because it imports MSAL directly. Shared code depends on the
 * [OneDriveRestClient] contract in `src/main`, so a flavor that drops MSAL still compiles.
 */
@Singleton
@Suppress("LongParameterList")
class OneDriveRestClientImpl(
    private val context: Context,
    private val pendingRevocationDao: PendingRevocationDao,
    private val networkCredentialsRepository: NetworkCredentialsRepository,
    private val applicationScope: CoroutineScope,
    private val reachabilityGate: com.sza.fastmediasorter.core.network.NetworkReachabilityGate,
    private val lifecycleBootstrapper:
    dagger.Lazy<com.sza.fastmediasorter.data.network.lifecycle.NetworkLifecycleBootstrapper>,
    private val msalAppProvider: OneDriveMsalAppProvider,
    private val boundAccount: String?,
) : OneDriveRestClient {

    /** Hilt entry point: the default client, bound to no account. */
    @Inject
    constructor(
        @ApplicationContext context: Context,
        pendingRevocationDao: PendingRevocationDao,
        networkCredentialsRepository: NetworkCredentialsRepository,
        @ApplicationScope applicationScope: CoroutineScope,
        reachabilityGate: com.sza.fastmediasorter.core.network.NetworkReachabilityGate,
        lifecycleBootstrapper:
        dagger.Lazy<com.sza.fastmediasorter.data.network.lifecycle.NetworkLifecycleBootstrapper>,
        msalAppProvider: OneDriveMsalAppProvider,
    ) : this(
        context,
        pendingRevocationDao,
        networkCredentialsRepository,
        applicationScope,
        reachabilityGate,
        lifecycleBootstrapper,
        msalAppProvider,
        null
    )

    override val provider = CloudProvider.ONEDRIVE

    private val auth = OneDriveAuthCoordinator(
        context,
        networkCredentialsRepository,
        applicationScope,
        msalAppProvider,
        boundAccount
    )
    private val transferHelper by lazy {
        OneDriveTransferHelper(context, GRAPH_API_BASE) { url, method, token, body ->
            auth.makeAuthenticatedRequest(url, method, token, body)
        }
    }

    override fun isAuthenticated(): Boolean = auth.isAuthenticated()

    override suspend fun tryRestoreForAccount(email: String): Boolean {
        lifecycleBootstrapper.get().ensureInitialized()
        return auth.tryRestoreForAccount(email)
    }

    override suspend fun tryRestoreFromStorage(): Boolean {
        lifecycleBootstrapper.get().ensureInitialized()
        return auth.tryRestoreFromStorage()
    }

    companion object {
        private const val GRAPH_API_BASE = "https://graph.microsoft.com/v1.0"

        // Best-effort token revoke endpoint; POST token=<accessToken> form-encoded
        private const val MSONLINE_REVOKE_URL =
            "https://login.microsoftonline.com/common/oauth2/v2.0/logout"

        // Real Graph item ids contain '!' and are at least this long; a shorter string is a folder name.
        private const val GRAPH_ITEM_ID_MIN_LENGTH = 32
        private const val MAX_LIST_PAGES = 100

        private val HTTP_SUCCESS_CODES = HttpURLConnection.HTTP_OK until HttpURLConnection.HTTP_MULT_CHOICE
    }

    /** S0195: trigger network lifecycle bootstrap on first OneDrive use. */
    override suspend fun authenticate(): AuthResult {
        lifecycleBootstrapper.get().ensureInitialized()
        reachabilityGate.requireAnyNetwork("Cloud-OneDrive")
        return auth.authenticate()
    }

    override fun signIn(activity: Activity, callback: (AuthResult) -> Unit) = auth.signIn(activity, callback)

    private suspend fun resolveAccessToken(): String? {
        if (!auth.isAuthenticated()) {
            tryRestoreFromStorage()
        }
        auth.ensureTokenFresh()
        return auth.accessToken
    }

    override suspend fun initialize(credentialsJson: String): Boolean =
        auth.initializeFromStored(credentialsJson)

    override suspend fun testConnection(): CloudResult<Boolean> = withContext(Dispatchers.IO) {
        recoverGraphFailure("Connection test failed", R.string.onedrive_connection_test_failed, withReason = true) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))

            val url = URL("$GRAPH_API_BASE/me/drive")
            val response = auth.makeAuthenticatedRequest(url, "GET", token)

            if (response.isSuccess) {
                if (auth.accountEmail == null) {
                    catchGraphFailure({ e -> Timber.w(e, "Failed to fetch user email") }) {
                        val userUrl = URL("$GRAPH_API_BASE/me")
                        val userResponse = auth.makeAuthenticatedRequest(userUrl, "GET", token)
                        if (userResponse.isSuccess) {
                            val userJson = JSONObject(userResponse.data ?: "{}")
                            auth.accountEmail = userJson.optString("userPrincipalName").takeIf { it.isNotEmpty() }
                                ?: userJson.optString("mail")
                        }
                    }
                }
                CloudResult.Success(true)
            } else {
                val reason = classifyHttpError(context, response.httpCode)
                CloudResult.Error(context.getString(R.string.onedrive_connection_test_failed, reason))
            }
        }
    }

    override fun getAccountEmail(): String? = auth.accountEmail

    override suspend fun listCachedAccounts(): List<String> {
        Timber.d("FMSAND-5680: onedrive listCachedAccounts")
        lifecycleBootstrapper.get().ensureInitialized()
        return auth.listCachedAccounts()
    }

    /**
     * Resolve folder ID from name if necessary.
     * If the ID looks like a name (short), it ensures the folder exists and returns its ID.
     */
    private suspend fun resolveOrEnsureFolder(idOrName: String?): String? {
        // Treat "root" like null so root operations target /me/drive/root instead of creating a "root" folder.
        if (idOrName.isNullOrEmpty() || idOrName == "root") return null
        val looksLikeName = !idOrName.contains("!") && idOrName.length < GRAPH_ITEM_ID_MIN_LENGTH
        val ensured = if (looksLikeName) ensureFolderExists(idOrName) else null
        return if (ensured is CloudResult.Success) ensured.data.id else idOrName
    }

    private suspend fun buildItemUrlFromReference(fileRef: String): URL {
        val actualRef = OneDriveRestClientUtils.normalizeCloudItemReference(fileRef)

        return if (actualRef.contains("/")) {
            val parts = actualRef.split("/", limit = 2)
            val resolvedFolderId = resolveOrEnsureFolder(parts[0])
            val encodedFileName = Uri.encode(parts[1])

            if (resolvedFolderId.isNullOrEmpty()) {
                URL("$GRAPH_API_BASE/me/drive/root:/$encodedFileName:")
            } else {
                URL("$GRAPH_API_BASE/me/drive/items/$resolvedFolderId:/$encodedFileName:")
            }
        } else {
            URL("$GRAPH_API_BASE/me/drive/items/$actualRef")
        }
    }

    override suspend fun listFiles(
        folderId: String?,
        pageToken: String?
    ): CloudResult<Pair<List<CloudFile>, String?>> = withContext(Dispatchers.IO) {
        recoverGraphFailure("Failed to list files", R.string.cloud_list_files_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))
            val resolvedFolderId = resolveOrEnsureFolder(folderId)

            val baseEndpoint = resolvedFolderId
                ?.let { "$GRAPH_API_BASE/me/drive/items/$it/children?\$expand=thumbnails" }
                ?: "$GRAPH_API_BASE/me/drive/root/children?\$expand=thumbnails"
            val endpoint = when {
                pageToken.isNullOrBlank() -> baseEndpoint
                pageToken.startsWith(GRAPH_API_BASE) -> pageToken
                else -> "$baseEndpoint&\$skiptoken=${Uri.encode(pageToken)}"
            }

            val url = URL(endpoint)
            val response = auth.makeAuthenticatedRequest(url, "GET", token)

            if (response.isSuccess && response.data != null) {
                val json = JSONObject(response.data)
                val items = json.getJSONArray("value")
                val cloudFiles = OneDriveRestClientUtils.parseItems(items, folderId ?: "root")

                val nextLink: String? = json.optString("@odata.nextLink")
                    .takeIf { it.startsWith(GRAPH_API_BASE) }

                CloudResult.Success(cloudFiles to nextLink)
            } else {
                CloudResult.Error(context.getString(R.string.cloud_list_files_failed))
            }
        }
    }

    override suspend fun listFolders(parentFolderId: String?): CloudResult<List<CloudFile>> = withContext(
        Dispatchers.IO
    ) {
        recoverGraphFailure("Failed to list folders", R.string.cloud_list_folders_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))

            var nextEndpoint: String? = parentFolderId
                ?.let { "$GRAPH_API_BASE/me/drive/items/$it/children?\$filter=folder ne null" }
                ?: "$GRAPH_API_BASE/me/drive/root/children?\$filter=folder ne null"
            val allFolders = mutableListOf<CloudFile>()
            var pageCount = 0

            while (nextEndpoint != null && pageCount < MAX_LIST_PAGES) {
                ensureActive()
                val response = auth.makeAuthenticatedRequest(URL(nextEndpoint), "GET", token)
                if (!response.isSuccess || response.data == null) {
                    return@withContext CloudResult.Error(context.getString(R.string.cloud_list_folders_failed))
                }
                val json = JSONObject(response.data)
                val items = json.getJSONArray("value")
                allFolders += OneDriveRestClientUtils.parseItems(items, parentFolderId ?: "root").filter { it.isFolder }
                nextEndpoint = json.optString("@odata.nextLink").takeIf { it.startsWith(GRAPH_API_BASE) }
                pageCount++
            }

            CloudResult.Success(allFolders)
        }
    }

    override suspend fun getFileMetadata(fileId: String): CloudResult<CloudFile> = withContext(Dispatchers.IO) {
        recoverGraphFailure(
            "OneDrive.getFileMetadata: EXCEPTION for fileId='$fileId'",
            R.string.cloud_metadata_failed
        ) {
            val actualFileId = OneDriveRestClientUtils.normalizeCloudItemReference(fileId)

            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))
            val url = URL("$GRAPH_API_BASE/me/drive/items/$actualFileId")

            val response = auth.makeAuthenticatedRequest(url, "GET", token)

            if (response.isSuccess && response.data != null) {
                val json = JSONObject(response.data)
                val parentId = json.optJSONObject("parentReference")?.optString("id", "root") ?: "root"
                val fileName = json.optString("name", "unknown")
                Timber.i("OneDrive.getFileMetadata: SUCCESS - fileName='$fileName', parentId='$parentId'")
                CloudResult.Success(OneDriveRestClientUtils.parseItem(json, parentId))
            } else {
                Timber.e("OneDrive.getFileMetadata: FAILED - ${response.errorMessage}")
                CloudResult.Error(
                    context.getString(R.string.cloud_metadata_failed),
                    isNotFound = response.httpCode == HttpURLConnection.HTTP_NOT_FOUND
                )
            }
        }
    }

    override suspend fun downloadFile(
        fileId: String,
        outputStream: OutputStream,
        progressCallback: ((TransferProgress) -> Unit)?
    ): CloudResult<Boolean> = withContext(Dispatchers.IO) {
        recoverGraphFailure(
            "OneDrive.downloadFile: EXCEPTION for fileId='$fileId'",
            R.string.download_failed,
            withReason = true
        ) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))
            val metadataUrl = buildItemUrlFromReference(fileId)
            val metadataResponse = auth.makeAuthenticatedRequest(metadataUrl, "GET", token)

            if (!metadataResponse.isSuccess || metadataResponse.data == null) {
                Timber.e("OneDrive.downloadFile: Failed to get metadata - ${metadataResponse.errorMessage}")
                return@withContext CloudResult.Error(oneDriveDownloadFailedMessage(context))
            }

            val json = JSONObject(metadataResponse.data)
            val downloadUrl = json.optString("@microsoft.graph.downloadUrl")
            val size = json.optLong("size", 0L)
            val fileName = json.optString("name", "unknown")

            Timber.i("OneDrive.downloadFile: Metadata retrieved - fileName='$fileName', size=$size bytes")

            if (downloadUrl.isEmpty()) return@withContext CloudResult.Error(oneDriveDownloadFailedMessage(context))
            transferHelper.downloadFromUrl(
                downloadUrl = downloadUrl,
                outputStream = outputStream,
                size = size,
                progressCallback = progressCallback
            )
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
    ): CloudResult<CloudFile> = withContext(Dispatchers.IO) {
        recoverGraphFailure("Failed to upload file", R.string.cloud_upload_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))
            val resolvedParentId = resolveOrEnsureFolder(parentFolderId)
            val useSession = OneDriveRestClientUtils.shouldUseUploadSession(fileSize)
            if (useSession) {
                return@withContext transferHelper.uploadViaSession(
                    token = token,
                    parentFolderId = resolvedParentId,
                    fileName = fileName,
                    fileSize = fileSize,
                    inputStream = inputStream,
                    overwrite = overwrite,
                    progressCallback = progressCallback
                )
            }

            val encodedName = Uri.encode(fileName)
            val conflictBehavior = OneDriveRestClientUtils.buildConflictBehavior(overwrite)
            val baseEndpoint = resolvedParentId?.let { "$GRAPH_API_BASE/me/drive/items/$it:/$encodedName:/content" }
                ?: "$GRAPH_API_BASE/me/drive/root:/$encodedName:/content"
            val endpoint = "$baseEndpoint?@microsoft.graph.conflictBehavior=$conflictBehavior"

            val url = URL(endpoint)
            val connection = url.openConnection() as HttpURLConnection
            connection.applyTimeouts(HttpTimeouts.uploadReadTimeoutMs(fileSize))
            connection.requestMethod = "PUT"
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", mimeType)
            connection.doOutput = true
            // S1361: see GoogleDriveMultipartUploader - a body with no declared length is buffered
            // whole in memory and drains after the response read has already started counting.
            if (fileSize > 0L) connection.setFixedLengthStreamingMode(fileSize)
            try {
                val outputStream = connection.outputStream
                transferHelper.copyStreamWithProgress(inputStream, outputStream, fileSize, progressCallback)
                outputStream.flush()

                val responseCode = connection.responseCode
                if (responseCode in HTTP_SUCCESS_CODES) {
                    val responseData = connection.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(responseData)
                    val parentId = json.optJSONObject("parentReference")?.optString("id", "root") ?: "root"
                    CloudResult.Success(OneDriveRestClientUtils.parseItem(json, parentId))
                } else if (responseCode == HttpURLConnection.HTTP_CONFLICT) {
                    CloudResult.Error(context.getString(R.string.error_reason_already_exists))
                } else {
                    val error = connection.errorStream?.bufferedReader()?.use { it.readText() } ?: "Unknown error"
                    Timber.e("Failed to upload file: HTTP $responseCode: $error")
                    CloudResult.Error(context.getString(R.string.cloud_upload_failed))
                }
            } finally {
                connection.disconnect()
            }
        }
    }

    override suspend fun createFolder(
        folderName: String,
        parentFolderId: String?
    ): CloudResult<CloudFile> = withContext(Dispatchers.IO) {
        recoverGraphFailure("Failed to create folder", R.string.cloud_create_folder_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))

            val resolvedParentId = resolveOrEnsureFolder(parentFolderId)
            val endpoint = resolvedParentId?.let { "$GRAPH_API_BASE/me/drive/items/$it/children" }
                ?: "$GRAPH_API_BASE/me/drive/root/children"

            val requestBody = JSONObject().apply {
                put("name", folderName)
                put("folder", JSONObject())
                put("@microsoft.graph.conflictBehavior", "rename")
            }.toString()

            val url = URL(endpoint)
            val response = auth.makeAuthenticatedRequest(url, "POST", token, requestBody)

            if (response.isSuccess && response.data != null) {
                val json = JSONObject(response.data)
                val parentId = json.optJSONObject("parentReference")?.optString("id", "root") ?: "root"
                CloudResult.Success(OneDriveRestClientUtils.parseItem(json, parentId))
            } else {
                CloudResult.Error(context.getString(R.string.cloud_create_folder_failed))
            }
        }
    }

    /** Finds folder by exact name in parent; returns null data if not found. */
    suspend fun findFolderByName(folderName: String, parentFolderId: String? = null): CloudResult<CloudFile?> =
        when (val r = listFolders(parentFolderId)) {
            is CloudResult.Success -> CloudResult.Success(r.data.firstOrNull { it.name == folderName })
            is CloudResult.Error -> {
                Timber.e("findFolderByName: list failed: ${r.message}")
                r
            }
        }

    /** Ensures folder exists; creates it if not found. */
    suspend fun ensureFolderExists(folderName: String, parentFolderId: String? = null): CloudResult<CloudFile> =
        when (val found = findFolderByName(folderName, parentFolderId)) {
            is CloudResult.Success -> {
                if (found.data != null) {
                    Timber.d("ensureFolderExists: '$folderName' exists with ID: ${found.data.id}")
                    CloudResult.Success(found.data)
                } else {
                    Timber.i("ensureFolderExists: '$folderName' not found, creating...")
                    createFolder(folderName, parentFolderId).also { r ->
                        if (r is CloudResult.Success) {
                            Timber.i("ensureFolderExists: created '$folderName' ID: ${r.data.id}")
                        } else if (r is CloudResult.Error) {
                            Timber.e("ensureFolderExists: create failed: ${r.message}")
                        }
                    }
                }
            }
            is CloudResult.Error -> {
                Timber.e("ensureFolderExists: list failed: ${found.message}")
                found
            }
        }

    override suspend fun deleteFile(fileId: String): CloudResult<Boolean> = withContext(Dispatchers.IO) {
        recoverGraphFailure("OneDrive.deleteFile: EXCEPTION for fileId='$fileId'", R.string.error_delete_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))
            val url = buildItemUrlFromReference(fileId)
            val response = auth.makeAuthenticatedRequest(url, "DELETE", token)

            if (response.isSuccess) {
                Timber.i("OneDrive.deleteFile: SUCCESS for fileId='$fileId'")
                CloudResult.Success(true)
            } else {
                Timber.e("OneDrive.deleteFile: FAILED - HTTP ${response.httpCode}")
                val msg = mappedOneDriveError(context, response.httpCode)
                    ?: context.getString(R.string.error_delete_failed)
                CloudResult.Error(msg)
            }
        }
    }

    override suspend fun renameFile(fileId: String, newName: String): CloudResult<CloudFile> = withContext(
        Dispatchers.IO
    ) {
        recoverGraphFailure("OneDrive.renameFile: EXCEPTION for fileId='$fileId'", R.string.rename_failed_generic) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))
            val requestBody = JSONObject().put("name", newName).toString()
            val url = buildItemUrlFromReference(fileId)
            val response = auth.makeAuthenticatedRequest(url, "PATCH", token, requestBody)

            if (response.isSuccess && response.data != null) {
                val json = JSONObject(response.data)
                val parentId = json.optJSONObject("parentReference")?.optString("id", "root") ?: "root"
                Timber.i("OneDrive.renameFile: SUCCESS - renamed to '$newName'")
                CloudResult.Success(OneDriveRestClientUtils.parseItem(json, parentId))
            } else {
                Timber.e("OneDrive.renameFile: FAILED - HTTP ${response.httpCode}")
                val msg = mappedOneDriveError(context, response.httpCode)
                    ?: context.getString(R.string.rename_failed_generic)
                CloudResult.Error(msg)
            }
        }
    }

    override suspend fun moveFile(fileId: String, newParentId: String): CloudResult<CloudFile> = withContext(
        Dispatchers.IO
    ) {
        recoverGraphFailure("Failed to move file", R.string.error_move_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))

            val requestBody = JSONObject()
                .put("parentReference", JSONObject().put("id", newParentId))
                .toString()

            val url = buildItemUrlFromReference(fileId)

            val response = auth.makeAuthenticatedRequest(url, "PATCH", token, requestBody)

            if (response.isSuccess && response.data != null) {
                val json = JSONObject(response.data)
                CloudResult.Success(OneDriveRestClientUtils.parseItem(json, newParentId))
            } else {
                val msg = mappedOneDriveError(context, response.httpCode)
                    ?: context.getString(R.string.error_move_failed)
                CloudResult.Error(msg)
            }
        }
    }

    override suspend fun copyFile(
        fileId: String,
        newParentId: String,
        newName: String?
    ): CloudResult<CloudFile> = withContext(Dispatchers.IO) {
        recoverGraphFailure("Failed to copy file", R.string.error_copy_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))

            val requestBody = JSONObject()
                .put("parentReference", JSONObject().put("id", newParentId))
                .apply { if (newName != null) put("name", newName) }
                .toString()

            val actualFileId = OneDriveRestClientUtils.normalizeCloudItemReference(fileId)
            val url = URL("$GRAPH_API_BASE/me/drive/items/$actualFileId/copy")
            val response = auth.makeAuthenticatedRequest(url, "POST", token, requestBody)
            val fallbackName = newName ?: actualFileId.substringAfterLast('/')

            when {
                response.httpCode == HttpURLConnection.HTTP_ACCEPTED && !response.locationHeader.isNullOrBlank() ->
                    transferHelper.pollCopyMonitor(
                        monitorUrl = response.locationHeader,
                        newParentId = newParentId,
                        fallbackName = fallbackName,
                        fetchMetadata = { id -> getFileMetadata(id) }
                    )
                response.isSuccess && !response.data.isNullOrBlank() ->
                    CloudResult.Success(OneDriveRestClientUtils.parseItem(JSONObject(response.data), newParentId))
                else -> CloudResult.Error(context.getString(R.string.error_copy_failed))
            }
        }
    }

    override suspend fun fileExists(fileName: String, parentId: String): CloudResult<Boolean> = withContext(
        Dispatchers.IO
    ) {
        recoverGraphFailure("Failed to check file existence", R.string.cloud_check_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))

            // S5196: asked by path rather than by a children filter - Graph then answers 404 for a free
            // name, and a parent given by name is answered without being created.
            val response = auth.makeAuthenticatedRequest(
                buildChildItemUrl(GRAPH_API_BASE, GRAPH_ITEM_ID_MIN_LENGTH, fileName, parentId),
                "GET",
                token
            )

            when {
                response.isSuccess -> CloudResult.Success(true)
                response.httpCode == HttpURLConnection.HTTP_NOT_FOUND -> CloudResult.Success(false)
                else -> CloudResult.Error(context.getString(R.string.cloud_check_failed))
            }
        }
    }

    override suspend fun searchFiles(query: String, mimeType: String?): CloudResult<List<CloudFile>> = withContext(
        Dispatchers.IO
    ) {
        recoverGraphFailure("Search failed", R.string.cloud_search_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))

            val encodedQuery = Uri.encode(query.replace("'", "''"))
            val url = URL("$GRAPH_API_BASE/me/drive/root/search(q='$encodedQuery')")
            val response = auth.makeAuthenticatedRequest(url, "GET", token)

            if (response.isSuccess && response.data != null) {
                val json = JSONObject(response.data)
                val items = json.getJSONArray("value")
                val cloudFiles = OneDriveRestClientUtils.parseItems(items, "search")
                CloudResult.Success(cloudFiles)
            } else {
                CloudResult.Error(context.getString(R.string.cloud_search_failed))
            }
        }
    }

    override suspend fun getThumbnail(fileId: String, size: Int): CloudResult<InputStream> = withContext(
        Dispatchers.IO
    ) {
        recoverGraphFailure("Failed to get thumbnail", R.string.cloud_thumbnail_failed) {
            val token = resolveAccessToken()
                ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))
            transferHelper.downloadThumbnail(token, fileId, size, context.getString(R.string.cloud_thumbnail_failed))
        }
    }

    /** Returns input stream for streaming; supports HTTP Range requests for seeking. */
    override suspend fun getFileInputStream(
        fileId: String,
        position: Long,
        length: Long
    ): CloudResult<InputStream> = handingOffCloseable { handOff ->
        withContext(Dispatchers.IO) {
            recoverGraphFailure("OneDrive.getFileInputStream: Exception", R.string.download_failed, withReason = true) {
                val token = resolveAccessToken()
                    ?: return@withContext CloudResult.Error(oneDriveReauthRequiredMessage(context))
                Timber.d("OneDrive.getFileInputStream: fileId='$fileId', pos=$position, len=$length")
                val url = URL("${buildItemUrlFromReference(fileId)}/content")
                val connection = url.openConnection() as HttpURLConnection
                connection.applyTimeouts(HttpTimeouts.STREAM_READ_MS)
                connection.setRequestProperty("Authorization", "Bearer $token")
                // Range header for streaming seek support
                if (position > 0 || length != -1L) {
                    val rangeHeader = if (length == -1L) {
                        "bytes=$position-"
                    } else {
                        "bytes=$position-${position + length - 1}"
                    }
                    connection.setRequestProperty("Range", rangeHeader)
                    Timber.d("OneDrive.getFileInputStream: Range=$rangeHeader")
                }
                // handOff owns only the returned stream; every other exit, a throw included, drops the socket here.
                var handedOff = false
                try {
                    val responseCode = connection.responseCode
                    if (responseCode == HttpURLConnection.HTTP_OK || responseCode == HttpURLConnection.HTTP_PARTIAL) {
                        Timber.i("OneDrive.getFileInputStream: OK HTTP $responseCode")
                        val stream = handOff.track(connection.inputStream)
                        handedOff = true
                        CloudResult.Success(stream)
                    } else {
                        val error = connection.errorStream?.bufferedReader()?.use { it.readText() }
                            ?: "HTTP $responseCode"
                        Timber.e("OneDrive.getFileInputStream: FAILED HTTP $responseCode: $error")
                        CloudResult.Error(oneDriveDownloadFailedMessage(context))
                    }
                } finally {
                    if (!handedOff) connection.disconnect()
                }
            }
        }
    }

    override suspend fun signOut(): CloudResult<Boolean> {
        // Capture token before clearing - best-effort server-side revocation queued to DB
        val tokenToRevoke = auth.captureToken()

        // Local sign-out on Main thread (delegates to coordinator)
        var signOutError: CloudResult.Error? = null
        auth.signOutLocal { e ->
            signOutError = CloudResult.Error(context.getString(R.string.cloud_sign_out_failed), e)
        }
        if (signOutError != null) return signOutError!!

        // Queue access token for best-effort revocation (MSAL clears refresh token locally).
        // Access tokens are short-lived (~1 h) but queuing provides an extra safety layer.
        if (tokenToRevoke != null) {
            withContext(Dispatchers.IO) {
                try {
                    pendingRevocationDao.insert(
                        PendingRevocationEntity(
                            provider = "onedrive",
                            token = tokenToRevoke,
                            revokeUrl = MSONLINE_REVOKE_URL
                        )
                    )
                    Timber.d("OneDriveRestClient: access token queued for revocation")
                } catch (e: SQLException) {
                    Timber.w(e, "OneDriveRestClient: failed to queue token for revocation")
                }
            }
        }

        return CloudResult.Success(true)
    }

    /**
     * Transport failures and a Graph response that does not parse are the recoverable outcomes of a
     * request; any other exception is a defect and propagates.
     */
    private inline fun <T> catchGraphFailure(onFailure: (Exception) -> T, block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        onFailure(e)
    } catch (e: JSONException) {
        onFailure(e)
    }

    private inline fun <T> recoverGraphFailure(
        logMessage: String,
        @StringRes errorRes: Int,
        withReason: Boolean = false,
        block: () -> CloudResult<T>
    ): CloudResult<T> = catchGraphFailure(
        onFailure = { e ->
            Timber.e(e, logMessage)
            val message = if (withReason) {
                context.getString(errorRes, e.message ?: context.getString(R.string.error_reason_unknown))
            } else {
                context.getString(errorRes)
            }
            CloudResult.Error(message, e)
        },
        block = block
    )
}

private fun oneDriveReauthRequiredMessage(context: Context): String =
    context.getString(R.string.cloud_auth_required, context.getString(R.string.onedrive))

private fun oneDriveDownloadFailedMessage(context: Context): String =
    context.getString(R.string.download_failed, context.getString(R.string.error_reason_unknown))

private fun buildChildItemUrl(
    graphApiBase: String,
    itemIdMinLength: Int,
    fileName: String,
    parentId: String
): URL {
    val name = Uri.encode(fileName)
    val isItemId = !parentId.contains('/') &&
        (parentId.contains('!') || parentId.length >= itemIdMinLength)
    val address = when {
        parentId.isEmpty() || parentId == "root" -> "root:/$name"
        isItemId -> "items/$parentId:/$name"
        else -> "root:/${parentId.trim('/').split('/').joinToString("/") { Uri.encode(it) }}/$name"
    }
    return URL("$graphApiBase/me/drive/$address")
}

private const val HTTP_CODE_UNAUTHORIZED = 401
private const val HTTP_CODE_FORBIDDEN = 403
private const val HTTP_CODE_NOT_FOUND = 404
private const val HTTP_CODE_CONFLICT = 409
private const val HTTP_CODE_TOO_MANY_REQUESTS = 429
private const val HTTP_CODE_INSUFFICIENT_STORAGE = 507
private const val HTTP_CODE_SERVER_MIN = 500
private const val HTTP_CODE_SERVER_MAX = 599

private fun mappedOneDriveError(context: Context, httpCode: Int?): String? = when (httpCode) {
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
        context.getString(R.string.cloud_auth_required, context.getString(R.string.onedrive))
    httpCode == HTTP_CODE_FORBIDDEN -> context.getString(R.string.error_reason_permission)
    httpCode == HTTP_CODE_NOT_FOUND -> context.getString(R.string.error_reason_not_found)
    httpCode == HTTP_CODE_CONFLICT -> context.getString(R.string.error_reason_already_exists)
    httpCode == HTTP_CODE_TOO_MANY_REQUESTS -> context.getString(R.string.error_reason_timeout)
    httpCode == HTTP_CODE_INSUFFICIENT_STORAGE -> context.getString(R.string.error_reason_disk_space)
    httpCode != null && httpCode in HTTP_CODE_SERVER_MIN..HTTP_CODE_SERVER_MAX ->
        context.getString(R.string.error_reason_network)
    else -> context.getString(R.string.error_reason_unknown)
}
