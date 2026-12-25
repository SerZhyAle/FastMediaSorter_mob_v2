package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.cache.UnifiedFileCache
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.data.cloud.CloudAuthenticationHelper
import com.sza.fastmediasorter.data.cloud.CloudLocations
import com.sza.fastmediasorter.data.cloud.CloudPathParser
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.network.ConnectionThrottleManager
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Downloads a `cloud://` (or legacy `cloud:/`) file into [UnifiedFileCache] so local players
 * (such as slideshow background music and inline audio pre-caching) can read it from disk.
 */
@Singleton
class DownloadCloudFileToCacheUseCase @Inject constructor(
    private val cloudPathParser: CloudPathParser,
    private val cloudAuthHelper: Lazy<CloudAuthenticationHelper>,
    private val fileCache: UnifiedFileCache,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    // Cloud clients and file streams surface IO, auth, and protocol failures; all map to cache miss.
    @Suppress("TooGenericExceptionCaught")
    suspend fun execute(
        cloudPath: String,
        fileSize: Long,
        displayName: String = cloudPath,
    ): File? = withContext(ioDispatcher) {
        if (fileSize > 0L) {
            val cached = fileCache.getCachedFile(cloudPath, fileSize)
            if (cached != null) {
                Timber.d("DownloadCloudFileToCache: cache HIT for $displayName")
                return@withContext cached
            }
        }

        val pathInfo = cloudPathParser.parseCloudPath(cloudPath)
        if (pathInfo == null || pathInfo.fileId.isBlank()) {
            Timber.w("DownloadCloudFileToCache: invalid cloud path: $cloudPath")
            return@withContext null
        }

        val stagingFile = fileCache.createStagingFile(cloudPath, fileSize)
        var completed = false
        try {
            val resourceKey = "cloud://" + CloudLocations.authorityOf(pathInfo.provider.name, pathInfo.accountKey)
            val bufferSize = ConnectionThrottleManager.getRecommendedBufferSize(resourceKey)
            val result = cloudAuthHelper.get().executeWithAutoReauth(pathInfo) { client ->
                BufferedOutputStream(stagingFile.outputStream(), bufferSize).use { out ->
                    client.downloadFile(pathInfo.fileId, out, null)
                }
            }
            if (result is CloudResult.Success && result.data) {
                val finalFile = fileCache.commitStagingFile(cloudPath, fileSize, stagingFile)
                completed = true
                Timber.d(
                    "DownloadCloudFileToCache: downloaded $displayName (${finalFile.length() / BYTES_PER_KIB} KB)"
                )
                finalFile
            } else {
                Timber.w("DownloadCloudFileToCache: download failed for $displayName - $result")
                null
            }
        } catch (e: Exception) {
            e.errorUnlessCancellation("DownloadCloudFileToCache: download failed for $displayName")
            null
        } finally {
            // Delete partial staging files on error AND on coroutine cancellation before CancellationException escapes.
            if (!completed) {
                stagingFile.delete()
            }
        }
    }

    private companion object {
        const val BYTES_PER_KIB = 1024L
    }
}
