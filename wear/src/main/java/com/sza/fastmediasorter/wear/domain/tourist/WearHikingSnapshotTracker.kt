package com.sza.fastmediasorter.wear.domain.tourist

import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * FMSAND-5669: the one owner of the hiking snapshot - the last Tourist position and the pressure history the
 * face-slot readings work from.
 *
 * A singleton because the complication services and the Tourist screen run in the same process at different
 * times, and a pressure trend needs at least an hour of samples that no single caller lives long enough to
 * collect.
 */
@Singleton
class WearHikingSnapshotTracker @Inject constructor(
    private val preferences: WearPreferencesRepository,
) {

    private val trendCalculator = WearPressureTrendCalculator()
    private val loadMutex = Mutex()
    private val persistMutex = Mutex()
    private val state = MutableStateFlow(WearHikingSnapshot.EMPTY)

    @Volatile
    private var loaded = false

    suspend fun current(): WearHikingSnapshot {
        ensureLoaded()
        return state.value
    }

    suspend fun recordFix(fix: WearHikingFix) {
        ensureLoaded()
        state.update { it.copy(fix = fix) }
        persist()
    }

    suspend fun recordPressure(sample: WearPressureSample) {
        ensureLoaded()
        state.update { it.copy(pressureSamples = trendCalculator.append(it.pressureSamples, sample)) }
        persist()
    }

    /**
     * Folds in the samples the Tourist screen collected. Only samples newer than the stored last one count:
     * the screen and the face slots sample the same barometer, so an older sample is one already held or one
     * that would bend the trend backwards in time.
     */
    suspend fun mergePressureSamples(samples: List<WearPressureSample>) {
        ensureLoaded()
        state.update { snapshot ->
            val lastAt = snapshot.pressureSamples.lastOrNull()?.atMillis ?: Long.MIN_VALUE
            val merged = samples
                .filter { it.atMillis > lastAt }
                .sortedBy { it.atMillis }
                .fold(snapshot.pressureSamples) { acc, sample -> trendCalculator.append(acc, sample) }
            snapshot.copy(pressureSamples = merged)
        }
        persist()
    }

    suspend fun trend(nowMillis: Long): WearPressureTrendResult =
        trendCalculator.trend(current().pressureSamples, nowMillis)

    private suspend fun ensureLoaded() {
        loadMutex.withLock {
            if (!loaded) {
                state.value = WearHikingSnapshotCodec.decode(preferences.hikingSnapshot.first())
                    ?: WearHikingSnapshot.EMPTY
                loaded = true
            }
        }
    }

    private suspend fun persist() {
        // Never write before the stored snapshot was read: an empty in-memory one would overwrite it.
        if (!loaded) return
        // Capture and write under one lock, so the last write on disk is always the newest state.
        persistMutex.withLock {
            preferences.setHikingSnapshot(WearHikingSnapshotCodec.encode(state.value))
        }
    }
}
