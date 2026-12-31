package com.sza.fastmediasorter.domain.usecase

import com.google.gson.Gson
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.WearOwnSyncNodesStore
import com.sza.fastmediasorter.data.local.db.FavoritesEntity
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.local.db.streamIdentity
import com.sza.fastmediasorter.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.domain.model.WearStreamPinsPayload
import com.sza.fastmediasorter.domain.repository.FavoritesRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.domain.usecase.streams.ObservePinnedStreamSourcesUseCase
import com.sza.fastmediasorter.service.WearDataLayerPaths
import com.sza.streams.catalog.StreamChannelIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * S2149: publishes the phone's pinned and starred stream channels to the watch.
 *
 * Shaped after [PushWearSettingsUseCase] - same envelope, same data-item transport. The set is always
 * sent whole, including when it is empty: a delta or a skipped empty push would leave the last pin
 * stuck on the watch with no way to withdraw it.
 */
class PushWearStreamPinsUseCase @Inject constructor(
    private val wearableRepository: WearableDataLayerRepository,
    private val gson: Gson,
    private val observePinnedSources: ObservePinnedStreamSourcesUseCase,
    private val favoritesRepository: FavoritesRepository,
    private val settingsRepository: SettingsRepository,
    private val ownSyncNodes: WearOwnSyncNodesStore
) {

    /** Outcome of a push attempt, distinguishing delivery from a STREAM-MARKS-SYNC rule 28 skip. */
    enum class PushOutcome { SENT, SENT_MIXED, SKIPPED_OWN_SYNC }

    suspend operator fun invoke(): Result<Unit> = pushWithOutcome().map {}

    suspend fun pushWithOutcome(): Result<PushOutcome> = push(observeMarks().first())

    /**
     * Returns true when at least one connected watch currently syncs its stream marks over its own server
     * (STREAM-MARKS-SYNC rule 28). Returns false when none do or when the connected-node lookup fails.
     */
    suspend fun hasOwnSyncConnectedWatch(): Boolean = runCatching {
        val own = ownSyncNodes.all()
        if (own.isEmpty()) return@runCatching false
        wearableRepository.getConnectedNodes().any { it.id in own }
    }.onFailure { it.rethrowIfCancellation() }
        .getOrDefault(false)

    private fun observeMarks(): Flow<WearStreamPinsPayload> = combine(
        observePinnedSources().map(::pinIdentities),
        favoritesRepository.getAllFavorites().map(::starIdentities),
        ::WearStreamPinsPayload
    ).distinctUntilChanged()

    private fun pinIdentities(sources: List<StreamSourceEntity>): List<String> =
        sources.map { it.streamIdentity() }

    private fun starIdentities(favorites: List<FavoritesEntity>): List<String> = favorites
        .filter { it.kind == FavoritesEntity.KIND_STREAM }
        .map { StreamChannelIdentity.of(it.uri) }
        .distinct()
        .sorted()

    /**
     * Collects the pinned set and republishes on every change, so pin, unpin and reorder all reach the
     * watch without each calling screen having to know a watch exists. Gated on [SettingsRepository]
     * enableWearCompanion.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAndPush(scope: CoroutineScope): Job = scope.launch {
        settingsRepository.getSettings()
            .map { it.enableWearCompanion }
            .distinctUntilChanged()
            .flatMapLatest { enabled ->
                if (enabled) {
                    observeMarks()
                } else {
                    emptyFlow()
                }
            }
            // The collector outlives the process's foreground, so nothing it touches may escape: an
            // unhandled throw here reaches the default uncaught-exception handler, which is a
            // process-wide surface this feature has no business taking down.
            .catch { Timber.w(it, "Wear stream pins: pinned-source stream failed") }
            .collectLatest { marks ->
                push(marks).onFailure { Timber.d("Wear stream pins not pushed: ${it.message}") }
            }
    }

    private suspend fun push(marks: WearStreamPinsPayload): Result<PushOutcome> = runCatching {
        val nodes = wearableRepository.getConnectedNodes()
        check(nodes.isNotEmpty()) { "No watch connected" }
        // STREAM-MARKS-SYNC rule 28: a watch that syncs over its own server entry is not sent the sets too.
        val own = ownSyncNodes.all()
        val hasOwnSync = nodes.any { it.id in own }
        if (nodes.all { it.id in own }) return@runCatching PushOutcome.SKIPPED_OWN_SYNC
        val payloadBytes = gson.toJson(marks).toByteArray(Charsets.UTF_8)
        val envelope = WearEventEnvelope(
            eventType = WearDataLayerPaths.EVENT_STREAM_PINS,
            sentAt = System.currentTimeMillis(),
            data = payloadBytes
        )
        wearableRepository.putEnvelopeDataItem(WearDataLayerPaths.STREAM_PINS, envelope)
        if (hasOwnSync) PushOutcome.SENT_MIXED else PushOutcome.SENT
    }.onFailure { it.rethrowIfCancellation() }
}
