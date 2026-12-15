package com.sza.fastmediasorter.wear.domain.tourist

// FMSAND-5665: mirror of app_v2 domain/tourist/SavedSpotMerger.kt; change both together.

import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot.Companion.TOMBSTONE_RETENTION_MS

/**
 * FMSAND-5665: merges the phone's and the watch's saved-spot lists.
 *
 * Union by id, the later change wins, a deletion wins a tie so a spot removed on one side at the same
 * instant it was touched on the other does not come back. Live spots are never dropped, even above the
 * fifty-spot cap: losing the place someone is walking back to is worse than an oversized list.
 */
object WearSavedSpotMerger {

    fun merge(local: List<WearSavedSpot>, remote: List<WearSavedSpot>, nowMillis: Long): List<WearSavedSpot> {
        val byId = LinkedHashMap<String, WearSavedSpot>()
        local.forEach { byId[it.id] = it }
        remote.forEach { incoming ->
            val existing = byId[incoming.id]
            byId[incoming.id] = if (existing == null) incoming else pick(existing, incoming)
        }
        val cutoff = nowMillis - TOMBSTONE_RETENTION_MS
        return byId.values.filterNot { it.deleted && it.modifiedAtMillis < cutoff }
    }

    fun sameContent(a: List<WearSavedSpot>, b: List<WearSavedSpot>): Boolean =
        a.size == b.size && a.associateBy { it.id } == b.associateBy { it.id }

    private fun pick(local: WearSavedSpot, remote: WearSavedSpot): WearSavedSpot = when {
        remote.modifiedAtMillis > local.modifiedAtMillis -> remote
        remote.modifiedAtMillis < local.modifiedAtMillis -> local
        remote.deleted && !local.deleted -> remote
        else -> local
    }
}
