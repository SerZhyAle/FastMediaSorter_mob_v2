package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.db.FavoritesEntity
import com.sza.fastmediasorter.data.local.db.streamIdentity
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamSourcesUseCase
import com.sza.streams.catalog.StreamChannelIdentity
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * S0783: maps favorites rows into browse [MediaFile]s. STREAM rows re-resolve their display name from
 *
 * S1851: the re-resolution is keyed by channel IDENTITY, not by the stored URL. Keyed by raw URL it
 * missed whenever the catalog re-published a channel under a cosmetically different address, and the
 * list then showed the name frozen at the moment the star was tapped - the same defect class S1842
 * fixed for the star itself, but quieter: a stale name reads as merely old, not as broken.
 * the live streams catalog by URL (falling back to the stored snapshot when the channel is no longer in
 * the catalog), so the favorites list shows the channel's current catalog title instead of a stale value
 * such as the URL tail. FILE rows are unchanged. Shared by both favorites-materialization sites
 * ([GetMediaFilesUseCase] virtual-resource branch and BrowseStateSyncManager) so the two cannot drift.
 *
 * The catalog list additionally de-dupes a redundant `head (head)` parenthetical (ui StreamTitleFormatter
 * / S0691); that ui-only nicety is intentionally not mirrored here to keep this use case free of a
 * ui-layer dependency - the catalog title is authoritative and this is the domain layer.
 */
class MaterializeFavoritesUseCase @Inject constructor(
    private val observeStreamSources: ObserveStreamSourcesUseCase,
    private val resourceRepository: ResourceRepository,
) {
    /**
     * Rows of a PIN-protected source are left out (SOURCE-PIN rule 2): the favourites list mixes sources,
     * so it cannot ask one PIN per row, and those files stay reachable inside their own source after its PIN.
     */
    suspend fun toMediaFiles(allFavorites: List<FavoritesEntity>): List<MediaFile> {
        val protectedIds = resourceRepository.getAllResourcesSync()
            .filter { it.isPinProtected }
            .mapTo(HashSet()) { it.id }
        val favorites = allFavorites.filter { it.resourceId !in protectedIds }
        // Batch-load the catalog once (identity -> title) so N stream favorites are not N point queries.
        val streamFavorites = favorites.count { it.kind == FavoritesEntity.KIND_STREAM }
        val catalogTitles: Map<String, String> =
            if (streamFavorites > 0) {
                observeStreamSources().first().associate { it.streamIdentity() to it.title }
            } else {
                emptyMap()
            }
        return favorites.map { entity ->
            MediaFile(
                path = entity.uri,
                name = entity.resolveName(catalogTitles),
                type = MediaType.entries.getOrElse(entity.mediaType) { MediaType.IMAGE },
                size = entity.size,
                createdDate = entity.dateModified,
                isFavorite = true,
                resourceId = entity.resourceId,
                // Favorites rows do not persist dimensions or duration; keep them unknown instead of 0.
                width = null,
                height = null,
                duration = null,
            )
        }
    }

    private fun FavoritesEntity.resolveName(catalogTitles: Map<String, String>): String =
        if (kind == FavoritesEntity.KIND_STREAM) {
            catalogTitles[StreamChannelIdentity.of(uri)] ?: displayName
        } else {
            displayName
        }
}
