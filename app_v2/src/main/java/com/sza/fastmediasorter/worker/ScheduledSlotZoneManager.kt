package com.sza.fastmediasorter.worker

import android.content.Context
import android.database.SQLException
import androidx.core.content.edit
import com.sza.fastmediasorter.domain.model.movedFromZone
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.widget.ScheduledTasksWidgetRefresher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the stored run slots in the device's current time zone. The zone they were computed in is
 * remembered here, because the change broadcast does not name the zone the device left and a
 * force-stopped app receives no broadcast at all.
 */
@Singleton
class ScheduledSlotZoneManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val scheduledOperationRepository: ScheduledOperationRepository,
) {
    // The change broadcast and the app start it triggers arrive together; a slot must move only once.
    private val mutex = Mutex()

    /** Moves the slots when the zone differs from the recorded one; with none recorded, only records it. */
    suspend fun moveSlotsToCurrentZone() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            val currentZoneId = TimeZone.getDefault().id
            val slotZoneId = preferences.getString(KEY_SLOT_ZONE, null)
            if (slotZoneId == currentZoneId) return@withContext
            if (slotZoneId == null || moveSlots(TimeZone.getTimeZone(slotZoneId))) {
                preferences.edit { putString(KEY_SLOT_ZONE, currentZoneId) }
            }
        }
    }

    /** False when the database refused, so the old zone stays recorded and the next call retries. */
    private suspend fun moveSlots(slotZone: TimeZone): Boolean =
        try {
            val now = System.currentTimeMillis()
            // Disabled rows too: switching one on again queues whatever slot it has stored.
            scheduledOperationRepository.getAll().first().forEach { stored ->
                val moved = stored.movedFromZone(slotZone, now)
                if (moved != stored) scheduledOperationRepository.update(moved)
            }
            Timber.i("ScheduledSlotZoneManager: slots moved from ${slotZone.id}")
            ScheduledTasksWidgetRefresher.refresh(context)
            true
        } catch (e: SQLException) {
            Timber.e(e, "ScheduledSlotZoneManager: could not move the slots from ${slotZone.id}")
            false
        }

    private companion object {
        const val PREFERENCES_NAME = "scheduled_slot_zone"
        const val KEY_SLOT_ZONE = "zone_id"
    }
}
