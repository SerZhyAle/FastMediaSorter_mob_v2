package com.sza.fastmediasorter.data.cloud.glide

import android.content.Context
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.data.DataFetcher
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey
import com.sza.fastmediasorter.data.cloud.CloudAccountClientsEntryPoint
import com.sza.fastmediasorter.data.cloud.CloudLocations
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.DropboxClient
import com.sza.fastmediasorter.data.cloud.OneDriveRestClient
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Entry point for accessing cloud clients via Hilt
 */
@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface CloudThumbnailEntryPoint {
    fun oneDriveClient(): OneDriveRestClient
    fun dropboxClient(): DropboxClient
}

/**
 * Glide ModelLoader for cloud thumbnail URLs.
 * Supports Google Drive, OneDrive, and Dropbox.
 * Handles authentication by adding access token to requests.
 */
class CloudThumbnailModelLoader(
    private val context: Context
) : ModelLoader<CloudThumbnailData, InputStream> {

    override fun buildLoadData(
        model: CloudThumbnailData,
        width: Int,
        height: Int,
        options: Options
    ): ModelLoader.LoadData<InputStream>? {
        // The account is part of the memory key so two accounts' equal Dropbox paths never share an entry.
        val account = model.accountKey?.let { "${it}_" }.orEmpty()
        return ModelLoader.LoadData(
            ObjectKey("${model.cloudProvider.name}_$account${model.fileId}"),
            CloudThumbnailDataFetcher(context, model)
        )
    }

    override fun handles(model: CloudThumbnailData): Boolean = true

    class Factory(private val context: Context) : ModelLoaderFactory<CloudThumbnailData, InputStream> {
        override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<CloudThumbnailData, InputStream> {
            return CloudThumbnailModelLoader(context)
        }

        override fun teardown() {
            // No-op
        }
    }
}

/**
 * DataFetcher that downloads cloud images with authentication.
 * Routes to correct cloud provider based on model.cloudProvider.
 */
class CloudThumbnailDataFetcher(
    private val context: Context,
    private val model: CloudThumbnailData
) : DataFetcher<InputStream> {

    // Written on Glide's source thread, read by cancel()/cleanup() on other Glide threads.
    @Volatile
    private var isCancelled = false

    @Volatile
    private var connection: HttpURLConnection? = null

    @Volatile
    private var resultStream: InputStream? = null

    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in InputStream>) {
        if (isCancelled) {
            callback.onLoadFailed(Exception("Request was cancelled"))
            return
        }

        // Glide already calls loadData on its bounded source executor; a raw Thread per request
        // escaped that bound while a large cloud folder scrolled. cancel() still disconnects.
        try {
            when {
                model.accountKey != null -> loadViaAccountClient(callback)
                model.cloudProvider == CloudProvider.GOOGLE_DRIVE -> loadGoogleDriveImage(callback)
                model.cloudProvider == CloudProvider.ONEDRIVE -> loadOneDriveImage(callback)
                else -> loadDropboxImage(callback)
            }
        } catch (e: Exception) {
            if (isCancelled) {
                Timber.d("CloudThumbnailDataFetcher: Load cancelled for ${model.cloudProvider}")
            } else {
                Timber.e(e, "Failed to load cloud image for provider ${model.cloudProvider}")
            }
            callback.onLoadFailed(e)
        }
    }

    private fun loadGoogleDriveImage(callback: DataFetcher.DataCallback<in InputStream>) {
        val accessToken = getGoogleAccessToken()
        if (accessToken == null) {
            callback.onLoadFailed(Exception("No Google Drive access token available"))
            return
        }

        if (isCancelled) {
            callback.onLoadFailed(Exception("Request was cancelled"))
            return
        }

        // Download thumbnail or full image with auth header
        val imageUrl = if (model.loadFullImage) {
            val fullImageUrl = "https://www.googleapis.com/drive/v3/files/${model.fileId}?alt=media"
            Timber.d("CloudThumbnailDataFetcher: Loading Google Drive FULL IMAGE from: $fullImageUrl")
            fullImageUrl
        } else {
            Timber.d("CloudThumbnailDataFetcher: Loading Google Drive THUMBNAIL from: ${model.thumbnailUrl}")
            model.thumbnailUrl
        }

        if (imageUrl.isNullOrBlank()) {
            Timber.d("CloudThumbnailDataFetcher: No thumbnail URL available for Google Drive file")
            callback.onLoadFailed(Exception("No thumbnail URL"))
            return
        }

        downloadWithAuth(imageUrl, "Bearer $accessToken", callback)
    }

    private fun loadOneDriveImage(callback: DataFetcher.DataCallback<in InputStream>) {
        try {
            val entryPoint = EntryPointAccessors.fromApplication(
                context,
                CloudThumbnailEntryPoint::class.java
            )
            val oneDriveClient = entryPoint.oneDriveClient()

            val authenticated = oneDriveClient.isAuthenticated() ||
                runBlocking { oneDriveClient.tryRestoreFromStorage() }
            if (!authenticated) {
                callback.onLoadFailed(Exception("OneDrive not authenticated"))
                return
            }

            if (isCancelled) {
                callback.onLoadFailed(Exception("Request was cancelled"))
                return
            }

            // Use download method from OneDriveRestClient
            val outputStream = ByteArrayOutputStream()
            val result = runBlocking {
                oneDriveClient.downloadFile(model.fileId, outputStream, null)
            }

            when (result) {
                is CloudResult.Success -> {
                    val imageData = outputStream.toByteArray()
                    Timber.d("CloudThumbnailDataFetcher: OneDrive downloaded ${imageData.size} bytes")
                    resultStream = ByteArrayInputStream(imageData)
                    callback.onDataReady(resultStream)
                }
                is CloudResult.Error -> {
                    Timber.e("CloudThumbnailDataFetcher: OneDrive download failed: ${result.message}")
                    callback.onLoadFailed(Exception(result.message))
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "CloudThumbnailDataFetcher: Failed to load OneDrive image")
            callback.onLoadFailed(e)
        }
    }

    private fun loadDropboxImage(callback: DataFetcher.DataCallback<in InputStream>) {
        try {
            val entryPoint = EntryPointAccessors.fromApplication(
                context,
                CloudThumbnailEntryPoint::class.java
            )
            val dropboxClient = entryPoint.dropboxClient()

            if (!dropboxClient.isAuthenticated()) {
                callback.onLoadFailed(Exception("Dropbox not authenticated"))
                return
            }

            if (isCancelled) {
                callback.onLoadFailed(Exception("Request was cancelled"))
                return
            }

            val dropboxPath = dropboxPathOf(model.fileId)

            Timber.d(
                "CloudThumbnailDataFetcher: Dropbox downloading from path: $dropboxPath " +
                    "(original fileId: ${model.fileId})"
            )

            // Use download method from DropboxClient
            val outputStream = ByteArrayOutputStream()
            val result = runBlocking {
                dropboxClient.downloadFile(dropboxPath, outputStream, null)
            }

            when (result) {
                is CloudResult.Success -> {
                    val imageData = outputStream.toByteArray()
                    Timber.d("CloudThumbnailDataFetcher: Dropbox downloaded ${imageData.size} bytes")
                    resultStream = ByteArrayInputStream(imageData)
                    callback.onDataReady(resultStream)
                }
                is CloudResult.Error -> {
                    Timber.e("CloudThumbnailDataFetcher: Dropbox download failed: ${result.message}")
                    callback.onLoadFailed(Exception(result.message))
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "CloudThumbnailDataFetcher: Failed to load Dropbox image")
            callback.onLoadFailed(e)
        }
    }

    /**
     * Converts the file id to the Dropbox path format. It can be just a filename ("image1.jpg"), a rooted
     * path, or a full cloud path ("cloud://dropbox/test_media/image1.jpg", with or without an account,
     * with one or two slashes after the provider).
     */
    private fun dropboxPathOf(fileId: String): String = when {
        fileId.startsWith("cloud://") -> "/" + CloudLocations.parse(fileId)?.rest.orEmpty().trimStart('/')
        fileId.startsWith("/") -> fileId
        else -> "/$fileId"
    }

    /**
     * Loads through the client of the account the model names (FMSAND-5674). Only a client that is
     * already signed in is used - Glide's executor must not restore a session, so a missing one fails
     * this request and the next browse load of the account registers it again.
     */
    private fun loadViaAccountClient(callback: DataFetcher.DataCallback<in InputStream>) {
        val accountClients = EntryPointAccessors.fromApplication(
            context,
            CloudAccountClientsEntryPoint::class.java
        ).accountClients()
        val client = accountClients.peek(model.cloudProvider, model.accountKey)
        if (client == null) {
            callback.onLoadFailed(Exception("${model.cloudProvider} account is not signed in"))
            return
        }
        val fileId = when (model.cloudProvider) {
            CloudProvider.DROPBOX -> dropboxPathOf(model.fileId)
            else -> model.fileId
        }
        val output = ByteArrayOutputStream()
        val loaded = runBlocking {
            if (model.loadFullImage || model.cloudProvider != CloudProvider.GOOGLE_DRIVE) {
                when (val result = client.downloadFile(fileId, output, null)) {
                    is CloudResult.Success -> CloudResult.Success(output.toByteArray())
                    is CloudResult.Error -> result
                }
            } else {
                when (val result = client.getThumbnail(fileId, ACCOUNT_THUMBNAIL_SIZE_PX)) {
                    is CloudResult.Success -> CloudResult.Success(result.data.use { it.readBytes() })
                    is CloudResult.Error -> result
                }
            }
        }
        when (loaded) {
            is CloudResult.Success -> {
                resultStream = ByteArrayInputStream(loaded.data)
                callback.onDataReady(resultStream)
            }
            is CloudResult.Error -> callback.onLoadFailed(Exception(loaded.message))
        }
    }

    private fun downloadWithAuth(
        imageUrl: String,
        authHeader: String,
        callback: DataFetcher.DataCallback<in InputStream>,
        isFallback: Boolean = false
    ) {
        val url = URL(imageUrl)
        connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Authorization", authHeader)
            connectTimeout = 15000
            readTimeout = if (model.loadFullImage) 60000 else 30000
        }

        val responseCode = connection!!.responseCode
        Timber.d("CloudThumbnailDataFetcher: HTTP response code = $responseCode")
        if (responseCode == HttpURLConnection.HTTP_OK) {
            val buffer = ByteArrayOutputStream()
            BufferedInputStream(connection!!.inputStream).use { input ->
                input.copyTo(buffer)
            }
            val imageSize = buffer.size()
            Timber.d("CloudThumbnailDataFetcher: Downloaded image size = $imageSize bytes (${imageSize / 1024} KB)")
            resultStream = ByteArrayInputStream(buffer.toByteArray())
            callback.onDataReady(resultStream)
        } else {
            // Google Drive thumbnailLink URLs are short-lived signed URLs (~1h TTL).
            // On 404, fetch a fresh thumbnailLink from the metadata API and retry once.
            if (!isFallback &&
                responseCode == HttpURLConnection.HTTP_NOT_FOUND &&
                model.cloudProvider == CloudProvider.GOOGLE_DRIVE &&
                !model.loadFullImage
            ) {
                connection?.disconnect()
                val freshUrl = fetchFreshGoogleDriveThumbnailUrl(model.fileId, authHeader)
                if (freshUrl != null) {
                    Timber.w("CloudThumbnailDataFetcher: thumbnailLink expired (404) - retrying with fresh URL for ${model.fileId}")
                    downloadWithAuth(freshUrl, authHeader, callback, isFallback = true)
                } else {
                    Timber.e("Cloud thumbnail failed: $responseCode - no fresh thumbnailLink available for ${model.fileId}")
                    callback.onLoadFailed(Exception("HTTP $responseCode"))
                }
            } else {
                val errorBody = try {
                    connection!!.errorStream?.bufferedReader()?.readText() ?: "Unknown error"
                } catch (e: Exception) {
                    "Could not read error"
                }
                Timber.e("Cloud thumbnail failed: $responseCode - $errorBody")
                callback.onLoadFailed(Exception("HTTP $responseCode"))
            }
        }
    }

    /**
     * Fetches a fresh [thumbnailLink] from the Drive Files metadata API.
     * Called as a fallback when the cached signed URL returns 404 (expired).
     */
    private fun fetchFreshGoogleDriveThumbnailUrl(fileId: String, authHeader: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://www.googleapis.com/drive/v3/files/$fileId?fields=thumbnailLink")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", authHeader)
                connectTimeout = 10000
                readTimeout = 10000
            }
            if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(body).optString("thumbnailLink").takeIf { it.isNotEmpty() }
            } else {
                null
            }
        } catch (e: Exception) {
            Timber.w(e, "CloudThumbnailDataFetcher: failed to fetch fresh thumbnailLink for $fileId")
            null
        } finally {
            // responseCode/read can throw before either branch's disconnect ran - finally covers both.
            conn?.disconnect()
        }
    }

    /**
     * S0200 Phase 04c: Drive thumbnail tokens now come from [GoogleIdentityRepository] via an
     * EntryPoint accessor (Glide's data fetcher is not Hilt-managed). Cold-start race handled
     * by the catch - returns null and Glide retries on the next thumbnail request.
     */
    private fun getGoogleAccessToken(): String? {
        freshCachedGoogleToken()?.let { return it }
        // One refresh for every fetcher that raced past an expired cache: the others re-check
        // under the lock and take the token the first one stored.
        return synchronized(tokenLock) {
            freshCachedGoogleToken() ?: fetchGoogleAccessToken()
        }
    }

    private fun freshCachedGoogleToken(): String? =
        cachedGoogleToken?.takeIf { System.currentTimeMillis() < googleTokenExpiryMs }

    private fun fetchGoogleAccessToken(): String? {
        return try {
            val entryPoint = EntryPointAccessors.fromApplication(
                context.applicationContext,
                CloudThumbnailIdentityEntryPoint::class.java
            )
            val identityRepo: GoogleIdentityRepository = entryPoint.identityRepository()
            val thumbnailScopes = entryPoint.googleDriveScopePolicy().thumbnailScopes
            val token = runBlocking { identityRepo.getAccessToken(thumbnailScopes)?.token }
            if (token != null) {
                // Expiry first: a lock-free reader that sees the new token must not pair it with the old expiry.
                googleTokenExpiryMs = System.currentTimeMillis() + TOKEN_TTL_MS
                cachedGoogleToken = token
            }
            token
        } catch (e: Exception) {
            Timber.e(e, "Error getting Drive access token via identity-domain (cold-start race? primary unbound?)")
            null
        }
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface CloudThumbnailIdentityEntryPoint {
        fun identityRepository(): GoogleIdentityRepository
        fun googleDriveScopePolicy(): GoogleDriveScopePolicy
    }

    override fun cleanup() {
        try {
            resultStream?.close()
        } catch (e: Exception) {
            // Ignore
        }
        try {
            connection?.disconnect()
        } catch (e: Exception) {
            // Ignore
        }
    }

    override fun cancel() {
        isCancelled = true
        try {
            connection?.disconnect()
        } catch (e: Exception) {
            // Ignore
        }
    }

    override fun getDataClass(): Class<InputStream> = InputStream::class.java

    override fun getDataSource(): DataSource = DataSource.REMOTE

    companion object {
        @Volatile private var cachedGoogleToken: String? = null
        @Volatile private var googleTokenExpiryMs: Long = 0L
        private val tokenLock = Any()
        private const val TOKEN_TTL_MS = 55L * 60L * 1000L // 55 min; Drive tokens live 60 min
        private const val ACCOUNT_THUMBNAIL_SIZE_PX = 512

        /** Call when Drive auth is revoked or user signs out. */
        fun invalidateGoogleTokenCache() {
            cachedGoogleToken = null
            googleTokenExpiryMs = 0L
        }
    }
}
