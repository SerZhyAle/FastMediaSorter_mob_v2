package com.sza.fastmediasorter.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sza.fastmediasorter.core.di.bootReceiverEntryPointOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException

/**
 * Re-queues scheduled operations after the device clock or time zone changed: a job already waiting
 * counts down on elapsed time and never notices. Separate from [ScheduledOperationsBootReceiver],
 * which the release manifest disables.
 */
class ScheduledOperationsClockChangeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_TIME_CHANGED && intent.action != Intent.ACTION_TIMEZONE_CHANGED) return
        val deps = bootReceiverEntryPointOrNull(context, "ScheduledOperationsClockChangeReceiver") ?: return
        val pendingResult = goAsync()
        deps.applicationScope().launch {
            try {
                // Ahead of the pause check: the card shows the stored slot even while nothing is queued.
                deps.scheduledSlotZoneManager().moveSlotsToCurrentZone()
                val settings = deps.settingsRepository().getSettings().first()
                if (settings.enableScheduledOperations && !settings.scheduledOperationsPaused) {
                    Timber.i("ScheduledOperationsClockChangeReceiver: clock changed - rescheduling")
                    deps.workManagerScheduler().rescheduleAll(keepRunning = true)
                }
            } catch (e: IOException) {
                Timber.e(e, "ScheduledOperationsClockChangeReceiver: could not read the scheduler settings")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
