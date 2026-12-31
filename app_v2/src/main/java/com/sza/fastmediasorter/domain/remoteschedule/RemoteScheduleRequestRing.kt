package com.sza.fastmediasorter.domain.remoteschedule

import com.google.gson.JsonObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-requester in-memory ring retaining the last [MAX_ENTRIES_PER_REQUESTER] answered schedule requests
 * (`DEVICE-EXCHANGE` 1.15 item `FT`), so a repeated `save` with the same `requestId` replays the stored
 * answer instead of creating a duplicate schedule or re-running an operation. Cleared on process restart.
 */
@Singleton
class RemoteScheduleRequestRing @Inject constructor() {

    private val entries = HashMap<String, LinkedHashMap<String, JsonObject>>()

    @Synchronized
    fun find(requesterId: String, requestId: String): JsonObject? =
        entries[requesterId]?.get(requestId)?.deepCopy()

    @Synchronized
    fun record(requesterId: String, requestId: String, answer: JsonObject) {
        val perRequester = entries.getOrPut(requesterId) { LinkedHashMap() }
        if (requestId in perRequester) {
            perRequester[requestId] = answer.deepCopy()
            return
        }
        while (perRequester.size >= MAX_ENTRIES_PER_REQUESTER) {
            val eldestKey = perRequester.keys.firstOrNull() ?: break
            perRequester.remove(eldestKey)
        }
        perRequester[requestId] = answer.deepCopy()
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    companion object {
        const val MAX_ENTRIES_PER_REQUESTER = 256
    }
}
