package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.WearOwnSyncNodesStore
import javax.inject.Inject

/**
 * Takes a watch's word on which way its stream marks travel (STREAM-MARKS-SYNC rule 28). A watch that is back on
 * the phone's way is sent the sets at once, which is how it asks for them.
 */
class ApplyWatchMarksWayUseCase @Inject constructor(
    private val ownSyncNodes: WearOwnSyncNodesStore,
    private val pushStreamPins: PushWearStreamPinsUseCase
) {

    suspend operator fun invoke(nodeId: String, payload: ByteArray) {
        val isOwnSync = payload.firstOrNull() == OWN_SYNC
        ownSyncNodes.set(nodeId, isOwnSync)
        // A watch that dropped out of reach meanwhile is served by the next change of a mark.
        if (!isOwnSync) pushStreamPins()
    }

    private companion object {
        const val OWN_SYNC: Byte = 1
    }
}
