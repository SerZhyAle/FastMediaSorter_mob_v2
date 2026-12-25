package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.db.FavoritesEntity
import com.sza.fastmediasorter.data.local.db.toStreamFavorite
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.data.util.StreamChannelIdentity
import com.sza.fastmediasorter.domain.repository.FavoritesRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * Applies a star the wearer put on, or took off, a stream channel. The watch's heart for a stream travels
 * in its favourites delta, so older watches are served by the same path.
 */
class ApplyWatchStreamStarUseCase @Inject constructor(
    private val streamSourceRepository: StreamSourceRepository,
    private val favoritesRepository: FavoritesRepository
) {

    suspend operator fun invoke(url: String, isStarred: Boolean) {
        val identity = StreamChannelIdentity.of(url)
        val stars = favoritesRepository.getAllFavorites().first().filter {
            it.kind == FavoritesEntity.KIND_STREAM && StreamChannelIdentity.of(it.uri) == identity
        }
        if (!isStarred) {
            stars.forEach { favoritesRepository.removeFavorite(it.uri) }
        } else if (stars.isEmpty()) {
            // A channel the phone does not know has no title or kind to store, so the star is ignored.
            streamSourceRepository.getByIdentityOrId(identity)?.let {
                favoritesRepository.addFavorite(it.toStreamFavorite())
            }
        }
    }
}
