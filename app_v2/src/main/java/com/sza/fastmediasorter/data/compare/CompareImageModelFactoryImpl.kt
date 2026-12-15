package com.sza.fastmediasorter.data.compare

import android.net.Uri
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.glide.CloudThumbnailData
import com.sza.fastmediasorter.data.network.glide.NetworkFileData
import com.sza.fastmediasorter.domain.compare.CompareImageModelFactory
import com.sza.fastmediasorter.domain.compare.CompareImageRequest
import com.sza.fastmediasorter.domain.compare.ComparePhotoItem
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CompareImageModelFactoryImpl @Inject constructor(
    private val resourceRepository: ResourceRepository,
) : CompareImageModelFactory {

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

    private fun buildCloudRequest(
        item: ComparePhotoItem,
        path: String,
        isGif: Boolean,
    ): CompareImageRequest {
        val provider = when {
            path.startsWith(CLOUD_GDRIVE_PREFIX, ignoreCase = true) ||
                path.startsWith(CLOUD_GDRIVE_ALT_PREFIX, ignoreCase = true) -> CloudProvider.GOOGLE_DRIVE
            path.startsWith(CLOUD_ONEDRIVE_PREFIX, ignoreCase = true) -> CloudProvider.ONEDRIVE
            path.startsWith(CLOUD_DROPBOX_PREFIX, ignoreCase = true) -> CloudProvider.DROPBOX
            else -> CloudProvider.GOOGLE_DRIVE
        }
        val fileId = if (provider == CloudProvider.DROPBOX) {
            val clean = path.substringAfter(CLOUD_DROPBOX_PREFIX).trimStart('/')
            "/$clean"
        } else {
            path.substringAfterLast('/')
        }
        val fullData = CloudThumbnailData(
            fileId = fileId,
            thumbnailUrl = item.thumbnailUrl.orEmpty(),
            loadFullImage = true,
            cloudProvider = provider,
        )
        val fallbackThumb = if (provider == CloudProvider.GOOGLE_DRIVE && !item.thumbnailUrl.isNullOrBlank()) {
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
        const val CLOUD_GDRIVE_PREFIX = "cloud://googledrive"
        const val CLOUD_GDRIVE_ALT_PREFIX = "cloud://google_drive"
        const val CLOUD_ONEDRIVE_PREFIX = "cloud://onedrive"
        const val CLOUD_DROPBOX_PREFIX = "cloud://dropbox"
        const val SMB_SCHEME = "smb://"
        const val SFTP_SCHEME = "sftp://"
        const val FTP_SCHEME = "ftp://"
        const val CONTENT_SCHEME = "content://"
        const val FILE_SCHEME = "file://"
    }
}
