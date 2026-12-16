package com.sza.fastmediasorter.data.cloud.glide

import androidx.annotation.Keep
import com.bumptech.glide.load.Key
import com.sza.fastmediasorter.data.cloud.CloudLocations
import com.sza.fastmediasorter.data.cloud.CloudProvider
import java.security.MessageDigest

/**
 * Data class for loading cloud images with authentication.
 * Supports Google Drive, OneDrive, and Dropbox.
 * Implements Key for Glide caching.
 *
 * @param thumbnailUrl The cloud thumbnail URL (used if loadFullImage is false)
 * @param fileId The cloud file ID (used for cache key stability and full image loading)
 * @param loadFullImage If true, loads full resolution image; if false, loads thumbnail
 * @param cloudProvider The cloud storage provider (GOOGLE_DRIVE, ONEDRIVE, DROPBOX)
 * @param accountKey FMSAND-5674: the account the file belongs to, null for an account-less location. It is
 *   part of the cache key, so two accounts' equal Dropbox paths never share a Glide entry.
 */
@Keep
data class CloudThumbnailData(
    val thumbnailUrl: String,
    val fileId: String,
    val loadFullImage: Boolean = false,
    val cloudProvider: CloudProvider = CloudProvider.GOOGLE_DRIVE,
    val accountKey: String? = null
) : Key {

    override fun updateDiskCacheKey(messageDigest: MessageDigest) {
        // Use provider + account + fileId + mode for stable cache key. An account-less model keeps the
        // exact key it had before accounts existed, so a single-account user keeps the disk cache.
        val mode = if (loadFullImage) "full" else "thumb"
        val providerPrefix = cloudProvider.name.lowercase()
        val accountPart = accountKey?.let { "${it}_" }.orEmpty()
        messageDigest.update("${providerPrefix}_${accountPart}${mode}_$fileId".toByteArray(Key.CHARSET))
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CloudThumbnailData) return false
        return fileId == other.fileId &&
               loadFullImage == other.loadFullImage &&
               cloudProvider == other.cloudProvider &&
               accountKey == other.accountKey
    }

    override fun hashCode(): Int {
        var result = fileId.hashCode()
        result = 31 * result + loadFullImage.hashCode()
        result = 31 * result + cloudProvider.hashCode()
        result = 31 * result + (accountKey?.hashCode() ?: 0)
        return result
    }

    companion object {
        /**
         * The model of the cloud file at [path]: its provider, account and provider-specific file id.
         * A path that names no known provider falls back to Google Drive with the last segment as id.
         * Dropbox addresses by rooted path, every other provider by the id in the last segment.
         */
        fun forLocation(path: String, thumbnailUrl: String?, loadFullImage: Boolean): CloudThumbnailData {
            val location = CloudLocations.parse(path)
            val provider = location?.provider ?: CloudProvider.GOOGLE_DRIVE
            val fileId = if (provider == CloudProvider.DROPBOX) {
                "/" + (location?.rest ?: path.substringAfterLast('/')).trimStart('/')
            } else {
                path.substringAfterLast('/')
            }
            return CloudThumbnailData(
                thumbnailUrl = thumbnailUrl.orEmpty(),
                fileId = fileId,
                loadFullImage = loadFullImage,
                cloudProvider = provider,
                accountKey = location?.accountKey
            )
        }
    }
}
