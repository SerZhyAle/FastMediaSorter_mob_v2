package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.repository.TouristSavedSpotsRepository
import com.sza.fastmediasorter.domain.repository.TouristSpotSyncPublisher
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/**
 * FMSAND-5665: rename, delete and select a saved spot.
 *
 * Every edit bumps the spot's modification time, so the watch merge keeps the newer version; a deletion
 * is written as a mark, never as removal, so the other side learns of it instead of restoring the spot.
 * Selecting a spot is not published: the arrow's target is each device's own choice.
 */
class EditTouristSpotsUseCase @Inject constructor(
    private val repository: TouristSavedSpotsRepository,
    private val publisher: TouristSpotSyncPublisher,
) {

    /** The saved spots for the list; the repository loads itself on the first edit or save. */
    val snapshot: StateFlow<SavedSpotsSnapshot> get() = repository.snapshot

    /** False for a blank name or a spot that is no longer live. */
    suspend fun rename(id: String, label: String, nowMillis: Long): Boolean {
        repository.ensureLoaded()
        val trimmed = label.trim().take(SavedSpotsSnapshot.MAX_LABEL_LENGTH)
        val spot = repository.snapshot.value.live.firstOrNull { it.id == id }
        if (trimmed.isEmpty() || spot == null) return false
        repository.upsert(spot.copy(label = trimmed, modifiedAtMillis = nowMillis))
        publisher.publish(repository.snapshot.value)
        return true
    }

    suspend fun delete(id: String, nowMillis: Long) {
        repository.ensureLoaded()
        val snapshot = repository.snapshot.value
        val spot = snapshot.spots.firstOrNull { it.id == id && !it.deleted } ?: return
        repository.upsert(spot.copy(deleted = true, modifiedAtMillis = nowMillis))
        if (snapshot.activeId == id) repository.setActive(null)
        publisher.publish(repository.snapshot.value)
    }

    suspend fun select(id: String?) {
        repository.ensureLoaded()
        repository.setActive(id)
    }
}
