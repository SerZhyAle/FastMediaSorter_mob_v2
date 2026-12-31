package com.sza.fastmediasorter.domain.streams

import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.local.db.streamIdentity
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeMarksEnvelopes
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.streams.StreamMarksAccountItem
import com.sza.fastmediasorter.data.streams.StreamMarksAccountKind
import com.sza.fastmediasorter.data.streams.StreamMarksAccountStore
import com.sza.fastmediasorter.data.streams.StreamMarksLastOutcome
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordStore
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObservePinnedStreamSourcesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.SyncStreamMarksUseCase
import com.sza.streams.catalog.StreamChannelIdentity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** Per-account sync state exposed to settings and status surfaces (STREAM-MARKS-SYNC rule 27). */
sealed interface StreamMarksAccountSyncState {
    data object Off : StreamMarksAccountSyncState
    data object Idle : StreamMarksAccountSyncState
    data object Syncing : StreamMarksAccountSyncState
    data class Synced(
        val syncedAtMs: Long,
        val outcome: StreamMarksLastOutcome,
    ) : StreamMarksAccountSyncState
    data class Failed(
        val failure: MarksFailure,
        val failedAtMs: Long? = null,
    ) : StreamMarksAccountSyncState
}

internal class StreamMarksSyncConfig(
    val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    val clock: () -> Long = System::currentTimeMillis,
    val awaitTimeoutMs: Long = DEFAULT_AWAIT_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_DEBOUNCE_MS = 1_500L
        const val DEFAULT_AWAIT_TIMEOUT_MS = 90_000L
    }
}

/** What one explicit "Sync now" left for one account that is on. */
data class StreamMarksAccountReport(
    val isDrive: Boolean,
    val displayName: String,
    val state: StreamMarksAccountSyncState,
) {
    // Rule 29: displayName is an email, login or server address and must not reach a log line.
    override fun toString(): String = "StreamMarksAccountReport(isDrive=$isDrive, state=$state)"
}

/**
 * Automatic sync coordinator for stream marks (STREAM-MARKS-SYNC 0.2 rules 20, 25, 27, 29 and 35).
 *
 * Modeled after [com.sza.fastmediasorter.domain.exchange.NotesSyncTriggerManager]: one conflated queue runs one sync
 * at a time on [ioDispatcher], triggered by opening the channel list, debounced local pin/star changes, exchange
 * `welcome` / `marks_changed` control frames, and explicit [syncNow]. While no account is enabled, no trigger flow
 * is collected and no carrier is called. An account that goes off stops a running sync it takes part in, and the
 * accounts that are still on start over.
 */
@Singleton
class StreamMarksSyncManager @Inject constructor(
    private val accountStore: StreamMarksAccountStore,
    private val records: StreamMarksRecordStore,
    private val sync: SyncStreamMarksUseCase,
    private val observePinnedStreams: ObservePinnedStreamSourcesUseCase,
    private val favoritesUseCase: FavoritesUseCase,
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    @ApplicationScope private val scope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    @Volatile
    internal var config: StreamMarksSyncConfig = StreamMarksSyncConfig()

    private val started = AtomicBoolean(false)
    private val stateLock = Any()

    private var latestItems: List<StreamMarksAccountItem> = emptyList()

    @Volatile
    private var currentEnabledKeys: Set<String> = emptySet()
    private var activeSyncKeys: Set<String> = emptySet()
    private var activeJob: Job? = null

    @Volatile
    private var activeQueue: Channel<Unit>? = null

    private val _accountStates = MutableStateFlow<Map<String, StreamMarksAccountSyncState>>(emptyMap())

    /** Current sync state keyed by account key. */
    val accountStates: StateFlow<Map<String, StreamMarksAccountSyncState>> = _accountStates.asStateFlow()

    /** Reactive sync state for one account key, defaulting to [StreamMarksAccountSyncState.Off]. */
    fun accountState(accountKey: String): Flow<StreamMarksAccountSyncState> =
        accountStates.map { it[accountKey] ?: StreamMarksAccountSyncState.Off }.distinctUntilChanged()

    /** Idempotent: starts observing account choices and manages trigger collectors while any account is on. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch(ioDispatcher) {
            accountStore.observeAccounts().collect(::onAccountsChanged)
        }
    }

    /** Rule 25: the user opened the channel list. */
    fun onStreamsListOpened() {
        enqueueSync()
    }

    /** Rule 25: explicit "Sync now" request. */
    fun syncNow() {
        enqueueSync()
    }

    /** The accounts that are on; empty while the sync is off everywhere or their list cannot be read. */
    suspend fun enabledAccounts(): List<StreamMarksAccountItem> = try {
        accountStore.accounts().filter { it.enabled && it.canTakePart }
    } catch (error: IOException) {
        Timber.w("StreamMarksSyncManager: account lookup failed (%s)", error.javaClass.simpleName)
        emptyList()
    }

    /**
     * [syncNow] plus the wait for its answers (rule 27). An account that has not answered within the timeout is
     * reported in the state it is in; the run itself goes on.
     */
    suspend fun syncNowAndAwait(): List<StreamMarksAccountReport> {
        val accounts = enabledAccounts()
        if (accounts.isEmpty()) return emptyList()
        val requestedAt = config.clock()
        syncNow()
        withTimeoutOrNull(config.awaitTimeoutMs) {
            accountStates.first { states -> accounts.all { isAnswered(states[it.key], requestedAt) } }
        }
        val states = accountStates.value
        return accounts.map { account ->
            val state = states[account.key]?.takeIf { isAnswered(it, requestedAt) }
            StreamMarksAccountReport(
                isDrive = account.kind == StreamMarksAccountKind.GOOGLE_DRIVE,
                displayName = account.displayName,
                state = state ?: StreamMarksAccountSyncState.Syncing,
            )
        }
    }

    private fun isAnswered(state: StreamMarksAccountSyncState?, sinceMs: Long): Boolean = when (state) {
        is StreamMarksAccountSyncState.Synced -> state.syncedAtMs >= sinceMs
        is StreamMarksAccountSyncState.Failed -> (state.failedAtMs ?: ZERO_MS) >= sinceMs
        else -> false
    }

    private fun enqueueSync() {
        activeQueue?.trySend(Unit)
    }

    private fun onAccountsChanged(items: List<StreamMarksAccountItem>) {
        val enabledKeys = items.filter { it.enabled && it.canTakePart }.mapTo(HashSet()) { it.key }
        synchronized(stateLock) {
            latestItems = items
            currentEnabledKeys = enabledKeys
            val isSyncStopped = !enabledKeys.containsAll(activeSyncKeys)
            if (isSyncStopped || enabledKeys.isEmpty()) {
                activeJob?.cancel()
                activeQueue = null
                activeSyncKeys = emptySet()
            }
            if (enabledKeys.isNotEmpty() && activeJob?.isActive != true) {
                val queue = Channel<Unit>(Channel.CONFLATED)
                activeQueue = queue
                activeJob = launchCollectors(queue, previous = activeJob)
                if (isSyncStopped) queue.trySend(Unit)
            }
            _accountStates.value = buildStatesLocked()
        }
    }

    private fun launchCollectors(queue: Channel<Unit>, previous: Job?): Job = scope.launch(ioDispatcher) {
        // A stopped sync ends the request it is in first, and then clears the states the next one would set.
        previous?.join()
        launch { collectLocalMarks(queue) }
        launch { tunnel.controlEvents.collect { onControl(null, it, queue) } }
        launch { receivers.events.collect { onControl(it.entry, it.envelope, queue) } }
        launch { queue.receiveAsFlow().collect { runSync() } }
    }

    private suspend fun collectLocalMarks(queue: Channel<Unit>) {
        combine(
            observePinnedStreams().map { sources ->
                sources.asSequence()
                    .filterNot { it.isBroadcast() }
                    .map { it.streamIdentity() }
                    .distinct()
                    .toList()
            },
            favoritesUseCase.observeFavoriteStreamIdentities(),
        ) { pins, favorites -> LocalMarksSnapshot(pins, favorites) }
            .distinctUntilChanged()
            .drop(INITIAL_SKIP_COUNT)
            .collectLatest { snapshot ->
                if (config.debounceMs > ZERO_MS) delay(config.debounceMs)
                if (!matchesShown(snapshot)) queue.trySend(Unit)
            }
    }

    // Rule 25: a change written by the sync itself matches record.shown and must not start a new sync.
    private suspend fun matchesShown(snapshot: LocalMarksSnapshot): Boolean {
        val shown = readShownOrNull() ?: return false
        val shownPins = shown.pins.map(StreamChannelIdentity::of)
        val shownFavorites = shown.favorites.mapTo(HashSet(), StreamChannelIdentity::of)
        return snapshot.pins == shownPins && snapshot.favorites == shownFavorites
    }

    private suspend fun readShownOrNull() = try {
        records.read().shown
    } catch (error: IOException) {
        Timber.w("StreamMarksSyncManager: record read failed (%s)", error.javaClass.simpleName)
        null
    }

    /** [origin] is the entry of the receive-only stream [envelope] was read on; null for the tunnel. */
    private suspend fun onControl(
        origin: DeviceExchangeAccountEntry?,
        envelope: DeviceExchangeEnvelope,
        queue: Channel<Unit>,
    ) {
        if (shouldSyncOnControl(origin, envelope)) {
            queue.trySend(Unit)
        }
    }

    private suspend fun shouldSyncOnControl(
        origin: DeviceExchangeAccountEntry?,
        envelope: DeviceExchangeEnvelope,
    ): Boolean {
        val isWelcome = envelope.type == DeviceExchangeEnvelope.TYPE_WELCOME
        val isChanged = envelope.type == ExchangeMarksEnvelopes.TYPE_MARKS_CHANGED
        val entry = if (isWelcome || isChanged) origin ?: tunnel.liveEntry else null
        val accountKey = entry?.let {
            StreamMarksAccountStore.EXCHANGE_KEY_PREFIX + StreamMarkAddress.idOf(it.identity)
        }
        return accountKey != null &&
            accountKey in currentEnabledKeys &&
            (!isChanged || isNewerRevision(accountKey, envelope))
    }

    private suspend fun isNewerRevision(accountKey: String, envelope: DeviceExchangeEnvelope): Boolean {
        val incoming = ExchangeMarksEnvelopes.parseChanged(envelope) ?: return false
        val stored = try {
            records.read().accounts[accountKey]?.revision ?: ZERO_MS
        } catch (error: IOException) {
            Timber.w("StreamMarksSyncManager: cursor read failed (%s)", error.javaClass.simpleName)
            ZERO_MS
        }
        return incoming > stored
    }

    private suspend fun runSync() {
        val enabled = try {
            accountStore.enabledCarriers()
        } catch (error: IOException) {
            Timber.w("StreamMarksSyncManager: carrier lookup failed (%s)", error.javaClass.simpleName)
            return
        }
        val carriers = startSyncing(enabled)
        if (carriers.isEmpty()) return
        try {
            val answers = sync(carriers)
            val now = config.clock()
            var failed = 0
            answers.forEach { (accountKey, result) ->
                val outcome = result.fold(
                    onSuccess = StreamMarksLastOutcome::fromResult,
                    onFailure = { error ->
                        failed++
                        Timber.w(
                            "StreamMarksSyncManager: account sync failed (%s)",
                            error.javaClass.simpleName,
                        )
                        StreamMarksLastOutcome.fromFailure(failureOf(error))
                    },
                )
                try {
                    accountStore.recordOutcome(accountKey, now, outcome)
                } catch (error: IOException) {
                    Timber.w("StreamMarksSyncManager: outcome save failed (%s)", error.javaClass.simpleName)
                }
            }
            Timber.d("StreamMarksSyncManager: sync done accounts=%d failed=%d", answers.size, failed)
        } finally {
            startSyncing(emptyList())
        }
    }

    /**
     * Marks the accounts of [carriers] as syncing and returns them, without one that went off since they were read:
     * from here on [onAccountsChanged] stops the run for it.
     */
    private fun startSyncing(carriers: List<StreamMarksCarrier>): List<StreamMarksCarrier> =
        synchronized(stateLock) {
            val running = carriers.filter { it.accountKey in currentEnabledKeys }
            activeSyncKeys = running.mapTo(HashSet()) { it.accountKey }
            _accountStates.value = buildStatesLocked()
            running
        }

    private fun buildStatesLocked(): Map<String, StreamMarksAccountSyncState> =
        latestItems.associate { item ->
            val state = when {
                !item.enabled || !item.canTakePart -> StreamMarksAccountSyncState.Off
                item.key in activeSyncKeys -> StreamMarksAccountSyncState.Syncing
                item.lastOutcome != null -> outcomeToState(item.lastOutcome, item.lastSyncAtMs)
                else -> StreamMarksAccountSyncState.Idle
            }
            item.key to state
        }

    private fun outcomeToState(
        outcome: StreamMarksLastOutcome,
        syncedAtMs: Long?,
    ): StreamMarksAccountSyncState = if (outcome.isSuccess) {
        StreamMarksAccountSyncState.Synced(
            syncedAtMs = syncedAtMs ?: ZERO_MS,
            outcome = outcome,
        )
    } else {
        StreamMarksAccountSyncState.Failed(
            failure = outcome.failure ?: MarksFailure.OTHER,
            failedAtMs = syncedAtMs,
        )
    }

    private fun failureOf(error: Throwable): MarksFailure = when (error) {
        is MarksSyncException -> error.failure
        is IOException -> MarksFailure.OFFLINE
        else -> MarksFailure.OTHER
    }

    private fun StreamSourceEntity.isBroadcast(): Boolean =
        listOfNotNull(sourceDeviceId, broadcastEndpoints, exchangeEntryId, exchangeBroadcastId).isNotEmpty()

    private data class LocalMarksSnapshot(
        val pins: List<String>,
        val favorites: Set<String>,
    )

    private companion object {
        const val ZERO_MS = 0L
        const val INITIAL_SKIP_COUNT = 1
    }
}
