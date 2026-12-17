package com.sza.fastmediasorter.data.link.nolegal

import com.sza.fastmediasorter.domain.usecase.link.OpenResult
import com.sza.fastmediasorter.domain.usecase.link.SiteBatchItem
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Instagram `/p/` posts carry images, not a video stream, so yt-dlp answers them with a list of
 * image URLs instead of the single-video result the strategy builds for a reel.
 */
internal object InstagramPhotoPostRoute {

    private const val MAX_ITEMS = 50
    private val INSTAGRAM_HOSTS = setOf("instagram.com", "www.instagram.com")

    fun matches(url: String): Boolean {
        val httpUrl = url.toHttpUrlOrNull() ?: return false
        return httpUrl.host.lowercase() in INSTAGRAM_HOSTS && httpUrl.pathSegments.firstOrNull() == "p"
    }

    fun resultFor(imageUrls: List<String>, label: String?): OpenResult {
        if (imageUrls.isEmpty()) return OpenResult.NotFound("ytdlp_no_images")
        return OpenResult.Batch(items = imageUrls.take(MAX_ITEMS).map { SiteBatchItem(url = it) }, label = label)
    }
}
