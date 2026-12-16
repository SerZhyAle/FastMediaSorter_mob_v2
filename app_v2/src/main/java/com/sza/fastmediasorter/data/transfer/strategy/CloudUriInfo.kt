package com.sza.fastmediasorter.data.transfer.strategy

import android.net.Uri
import com.sza.fastmediasorter.data.cloud.CloudLocations
import com.sza.fastmediasorter.data.cloud.CloudProvider
import timber.log.Timber

/**
 * Parsed `cloud://<provider>[~<account>]/<id-or-path>` reference. [accountKey] is null for an
 * account-less location (see [CloudLocations]).
 */
internal data class CloudUriInfo(
    val provider: CloudProvider,
    val idOrPath: String,
    val segments: List<String>,
    val accountKey: String? = null
) {
    val fileIdForDownload: String
        get() = segments.lastOrNull() ?: idOrPath
}

internal fun parseCloudUri(rawPath: String): CloudUriInfo? {
    // The account is cut off first so the Uri-based path decoding below sees exactly the string it
    // saw before account-form locations existed.
    val location = CloudLocations.parse(rawPath) ?: return null

    return runCatching {
        val uri = Uri.parse(CloudLocations.format(location.provider, null, location.rest))
        val idOrPath = uri.path?.removePrefix("/").orEmpty()
        if (idOrPath.isBlank()) {
            null
        } else {
            CloudUriInfo(location.provider, idOrPath, uri.pathSegments, location.accountKey)
        }
    }.onFailure { Timber.e(it, "CloudUriInfo: failed to parse cloud uri: $rawPath") }.getOrNull()
}

/**
 * A single segment is ambiguous - it can be either a folder id or a file id - so it is reported as
 * "no parent" rather than guessed at.
 */
internal fun splitParentAndName(info: CloudUriInfo): Pair<String, String?> {
    if (info.segments.size < 2) return "" to null

    val parentSegments = info.segments.dropLast(1)
    val parentIdOrPath = when (info.provider) {
        CloudProvider.DROPBOX -> "/" + parentSegments.joinToString("/")
        else -> parentSegments.joinToString("/")
    }
    return parentIdOrPath to info.segments.last()
}

internal fun guessMimeType(fileName: String): String {
    val extension = fileName.substringAfterLast('.', "").lowercase()
    return when (extension) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        else -> "application/octet-stream"
    }
}
