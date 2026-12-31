package com.sza.fastmediasorter.ui.browse.managers

import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.usecase.TrackDriveScopeNoticeUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Decides when Browse shows the one-time notice that a saved Google Drive folder is out of reach.
 *
 * The notice stays due until it is acknowledged, not until it is first drawn, so a rotation or a refresh
 * cannot swallow it unread.
 */
class BrowseDriveScopeNoticeManager(
    private val trackNotice: TrackDriveScopeNoticeUseCase,
    private val scope: CoroutineScope
) {

    private val _isDue = MutableStateFlow(false)
    val isDue: StateFlow<Boolean> = _isDue.asStateFlow()

    /**
     * [emptyResource] carries the resource while its listing is empty and null otherwise. Each new empty
     * listing is judged again, because the first one can come before the user has signed in.
     */
    fun observe(emptyResource: Flow<MediaResource?>) {
        scope.launch {
            emptyResource
                .distinctUntilChangedBy { it?.id }
                .filterNotNull()
                .collectLatest { resource ->
                    if (!_isDue.value) _isDue.value = trackNotice.isOwed(resource)
                }
        }
    }

    /** The user has read the notice for [resourceId]; stored first, so a refresh in between cannot revive it. */
    fun acknowledge(resourceId: Long) {
        scope.launch {
            trackNotice.acknowledge(resourceId)
            _isDue.value = false
        }
    }
}
