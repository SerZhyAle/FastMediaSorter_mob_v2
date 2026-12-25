package com.sza.fastmediasorter.ui.xr.helpers

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.xr.VrContinuation
import com.sza.fastmediasorter.core.xr.VrLaunchInput
import com.sza.fastmediasorter.core.xr.VrLaunchMode
import com.sza.fastmediasorter.core.xr.VrSlideshowSettings
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.ui.player.PlaybackControlPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * How an immersive session goes on after a file. A live flat player hands that over with the launch;
 * for any other entry it is what the flat player would read for the same resource when it opens.
 */
class VrContinuationResolver @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val getResources: GetResourcesUseCase,
    private val settingsRepository: SettingsRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    /** Suspends only for an entry that carries nothing. */
    suspend fun resolve(input: VrLaunchInput): VrContinuation {
        val carried = input.continuation
        return when {
            carried != null -> carried
            input.launchMode == VrLaunchMode.DIAGNOSTIC_PLAYLIST -> SAMPLE_LIST
            else -> stored(input.resourceId)
        }
    }

    private suspend fun stored(resourceId: Long?): VrContinuation = withContext(ioDispatcher) {
        val prefs = context.getSharedPreferences(PlaybackControlPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        VrContinuation.stored(
            playbackOrder = PlaybackControlPreferences.loadMode(prefs, resourceId ?: NO_RESOURCE, MediaType.VIDEO),
            resource = resourceId?.let { getResources.getById(it) },
            settings = settingsRepository.getSettings().first(),
        )
    }

    private companion object {
        // No resource has this id, so the lookup falls through to the order chosen last anywhere.
        const val NO_RESOURCE = -1L

        // The built-in samples have no flat player to compare with: each one is held until it is left.
        val SAMPLE_LIST = VrContinuation(
            playbackOrder = PlaybackOrderMode.REPEAT_ONE,
            slideshow = VrSlideshowSettings(intervalMs = null),
        )
    }
}
