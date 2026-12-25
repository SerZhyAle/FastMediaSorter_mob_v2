package com.sza.fastmediasorter.ui.xr.helpers

import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.domain.repository.PlaybackPositionRepository
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Writes the position reached in an immersive session to the store the flat player resumes from.
 *
 * The write starts while the immersive screen is on its way out, so it runs in the application scope
 * and not in the scope of that screen.
 */
class VrReachedPositionStore @Inject constructor(
    private val positions: Lazy<PlaybackPositionRepository>,
    @ApplicationScope private val applicationScope: CoroutineScope,
) {
    fun save(path: String, positionMs: Long, durationMs: Long) {
        applicationScope.launch { positions.get().savePosition(path, positionMs, durationMs) }
    }
}
