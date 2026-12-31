package com.sza.fastmediasorter.wear.data.repository

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * A tap that changed a pin or a stream star. Only the person's own writes mark it, so a change the sync wrote starts
 * no sync. Process-wide, like the favourites write lock: that repository is bound unscoped.
 */
object WearStreamMarksUserChanges {

    private val mutableChanges =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val changes: SharedFlow<Unit> = mutableChanges.asSharedFlow()

    fun mark() {
        mutableChanges.tryEmit(Unit)
    }
}
