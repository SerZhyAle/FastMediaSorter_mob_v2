package com.sza.fastmediasorter.data.compare

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.bumptech.glide.Glide
import com.bumptech.glide.signature.ObjectKey
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.glide.CloudThumbnailData
import com.sza.fastmediasorter.data.network.glide.NetworkFileData
import com.sza.fastmediasorter.domain.compare.CompareImageModelFactory
import com.sza.fastmediasorter.domain.compare.CompareImageRequest
import com.sza.fastmediasorter.domain.compare.ComparePhotoItem
import com.sza.fastmediasorter.domain.compare.ImagePixelSize
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ExecutionException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CompareImageModelFactoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val resourceRepository: ResourceRepository,
) : CompareImageModelFactory {

    override suspend fun readPixelSize(request: CompareImageRequest): ImagePixelSize? =
        withContext(Dispatchers.IO) {
            try {
                when (val model = request.glideModel) {
                    is File -> readHeader { model.inputStream() }
                    is Uri -> readHeader { context.contentResolver.openInputStream(model) }
                    else -> readCachedSource(request)
                }
            } catch (e: IOException) {
                logUnreadableSize(request, e)
                null
            } catch (e: SecurityException) {
                logUnreadableSize(request, e)
                null
            } catch (e: ExecutionException) {
                logUnreadableSize(request, e)
                null
            }
        }

    override suspend fun buildRequest(
        item: ComparePhotoItem,
        resource: MediaResource?,
    ): CompareImageRequest {
        val path = item.path
        val isGif = item.type == MediaType.GIF || path.endsWith(GIF_EXTENSION, ignoreCase = true)
        val effectiveType = resolveResourceType(path, resource?.type)
        return when {
            effectiveType == ResourceType.CLOUD || path.startsWith(CLOUD_SCHEME, ignoreCase = true) -> {
                buildCloudRequest(item, path, isGif)
            }
            effectiveType == ResourceType.SMB ||
                effectiveType == ResourceType.SFTP ||
                effectiveType == ResourceType.FTP -> {
                buildNetworkRequest(item, resource, path, isGif)
            }
            path.startsWith(CONTENT_SCHEME, ignoreCase = true) -> {
                CompareImageRequest(
                    glideModel = Uri.parse(path),
                    cacheKey = "${path}_${item.size}",
                    isGif = isGif,
                    isRemote = false,
                )
            }
            else -> {
                val file = if (path.startsWith(FILE_SCHEME, ignoreCase = true)) {
                    File(Uri.parse(path).path.orEmpty())
                } else {
                    File(path)
                }
                CompareImageRequest(
                    glideModel = file,
                    cacheKey = "${file.path}_${item.size}_${item.createdDate}",
                    isGif = isGif,
                    isRemote = false,
                )
            }
        }
    }

    // The pane's load left a remote file's bytes in Glide's disk cache under this model and signature.
    private suspend fun readCachedSource(request: CompareImageRequest): ImagePixelSize? {
        val glide = Glide.with(context)
        val target = glide.downloadOnly()
            .load(request.glideModel)
            .signature(ObjectKey(request.cacheKey))
            .submit()
        return try {
            val source = runInterruptible { target.get() }
            readHeader { source.inputStream() }
        } finally {
            glide.clear(target)
        }
    }

    private fun readHeader(open: () -> InputStream?): ImagePixelSize? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        // BitmapFactory turns a HEIF picture itself, so its bounds are already the displayed ones.
        val rotation = if (bounds.outMimeType in HEIF_MIME_TYPES) {
            0
        } else {
            open()?.use { ExifInterface(it).rotationDegrees } ?: 0
        }
        return ImagePixelSize.displayed(bounds.outWidth, bounds.outHeight, rotation)
    }

    private fun logUnreadableSize(request: CompareImageRequest, error: Exception) {
        Timber.w(error, "CompareImageModelFactory: no pixel size for %s", request.cacheKey)
    }

    private fun buildCloudRequest(
        item: ComparePhotoItem,
        path: String,
        isGif: Boolean,
    ): CompareImageRequest {
        val fullData = CloudThumbnailData.forLocation(path, item.thumbnailUrl, loadFullImage = true)
        val fallbackThumb = if (
            fullData.cloudProvider == CloudProvider.GOOGLE_DRIVE && !item.thumbnailUrl.isNullOrBlank()
        ) {
            fullData.copy(loadFullImage = false)
        } else {
            null
        }
        return CompareImageRequest(
            glideModel = fullData,
            cacheKey = path,
            fallbackThumbnailModel = fallbackThumb,
            isGif = isGif,
            isRemote = true,
        )
    }

    private suspend fun buildNetworkRequest(
        item: ComparePhotoItem,
        resource: MediaResource?,
        path: String,
        isGif: Boolean,
    ): CompareImageRequest {
        val credentialsId = resource?.credentialsId
            ?: item.resourceId?.let { resourceRepository.getResourceById(it)?.credentialsId }
        val networkData = NetworkFileData(
            path = path,
            credentialsId = credentialsId,
            loadFullImage = true,
            highPriority = true,
            size = item.size,
            createdDate = item.createdDate,
        )
        return CompareImageRequest(
            glideModel = networkData,
            cacheKey = networkData.getCacheKey(),
            isGif = isGif,
            isRemote = true,
        )
    }

    private fun resolveResourceType(path: String, fallback: ResourceType?): ResourceType = when {
        path.startsWith(CLOUD_SCHEME, ignoreCase = true) -> ResourceType.CLOUD
        path.startsWith(SMB_SCHEME, ignoreCase = true) -> ResourceType.SMB
        path.startsWith(SFTP_SCHEME, ignoreCase = true) -> ResourceType.SFTP
        path.startsWith(FTP_SCHEME, ignoreCase = true) -> ResourceType.FTP
        else -> fallback ?: ResourceType.LOCAL
    }

    private companion object {
        const val GIF_EXTENSION = ".gif"
        const val CLOUD_SCHEME = "cloud://"
        const val SMB_SCHEME = "smb://"
        const val SFTP_SCHEME = "sftp://"
        const val FTP_SCHEME = "ftp://"
        const val CONTENT_SCHEME = "content://"
        const val FILE_SCHEME = "file://"
        val HEIF_MIME_TYPES = setOf("image/heif", "image/heic")
    }
}
