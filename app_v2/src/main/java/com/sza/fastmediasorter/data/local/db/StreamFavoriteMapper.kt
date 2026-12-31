package com.sza.fastmediasorter.data.local.db

import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.SyntheticResourceIds

private const val MEDIA_KIND_AUDIO = "AUDIO"

/** The star of a channel as the shared favorites table keeps it; every writer of a stream star goes through here. */
fun StreamSourceEntity.toStreamFavorite(): FavoritesEntity = FavoritesEntity(
    uri = url,
    resourceId = SyntheticResourceIds.STREAM,
    displayName = title,
    // VIDEO and RTSP both render and open as video.
    mediaType = (if (mediaKind == MEDIA_KIND_AUDIO) MediaType.AUDIO else MediaType.VIDEO).ordinal,
    size = 0L,
    lastKnownPath = url,
    dateModified = addedAt,
    kind = FavoritesEntity.KIND_STREAM,
    streamMediaKind = mediaKind,
)
