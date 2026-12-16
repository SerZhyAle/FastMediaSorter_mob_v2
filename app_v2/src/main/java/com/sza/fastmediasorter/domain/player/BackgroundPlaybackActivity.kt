package com.sza.fastmediasorter.domain.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether background audio playback, or its active buffering, is keeping the process and the exchange control
 * stream alive. Memory only, like [BroadcastPlaybackSessions]: the audio service publishes it and domain code
 * reads it here, so neither layer has to name the service class.
 */
object BackgroundPlaybackActivity {

    private val mutableActive = MutableStateFlow(false)

    val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    fun publish(active: Boolean) {
        mutableActive.value = active
    }
}
