package com.sza.fastmediasorter.core.security

import com.sza.fastmediasorter.domain.model.MediaResource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * The PIN gate of one opened source (contract SOURCE-PIN, rule 2). Held by the screen's ViewModel, so a
 * rotation keeps the source open while a newly opened screen starts locked.
 *
 * Synthetic sources (favourites, streams) carry negative ids and no PIN, so they start open.
 */
class SourcePinSession(private val resourceId: Long, launchProof: String?) : SourcePinProofHost {

    private val unlocked = MutableStateFlow(resourceId < 0L || SourcePinProofs.redeem(launchProof, resourceId))

    private val _awaitingPin = MutableStateFlow<MediaResource?>(null)

    /** The source whose PIN the screen must ask for now, or null. */
    val awaitingPin: StateFlow<MediaResource?> = _awaitingPin.asStateFlow()

    /** Returns once [resource] may be read. Call it before the first read of any of its files. */
    suspend fun awaitAccess(resource: MediaResource) {
        if (resource.isPinProtected && !unlocked.value) {
            _awaitingPin.value = resource
            awaitUnlocked()
        }
        unlocked.value = true
    }

    suspend fun awaitUnlocked() {
        unlocked.first { it }
    }

    fun unlock() {
        unlocked.value = true
        _awaitingPin.value = null
    }

    override fun sourcePinProofFor(resourceId: Long): String? =
        if (resourceId == this.resourceId && unlocked.value) SourcePinProofs.issue(resourceId) else null
}
