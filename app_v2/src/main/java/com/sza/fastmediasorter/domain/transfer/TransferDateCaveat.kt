package com.sza.fastmediasorter.domain.transfer

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class DateNotPreservedReason {
    REMOTE_SERVER_IGNORED,
    LOCAL_STORAGE_FORBADE,
}

/**
 * Coroutine-scoped collector for non-fatal file date preservation caveats during a transfer job.
 * Deduplicates reasons so the UI shows at most one plain notice per job.
 */
class TransferDateCaveatCollector : AbstractCoroutineContextElement(Key) {
    // newSetFromMap avoids ConcurrentHashMap.newKeySet(), which requires API 24+.
    private val reasons: MutableSet<DateNotPreservedReason> =
        Collections.newSetFromMap(ConcurrentHashMap<DateNotPreservedReason, Boolean>())

    fun record(reason: DateNotPreservedReason) {
        reasons.add(reason)
    }

    fun snapshot(): Set<DateNotPreservedReason> = reasons.toSet()

    companion object Key : CoroutineContext.Key<TransferDateCaveatCollector>
}
