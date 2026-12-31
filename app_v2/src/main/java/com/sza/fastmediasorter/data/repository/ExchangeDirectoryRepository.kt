package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.cloud.GoogleDriveSftpRendezvousDataSource
import com.sza.fastmediasorter.data.cloud.helpers.DriveAppDataFailure
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectoryWatcher
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeNotEnrolledException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealedContentOpener
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateUntrustedException
import com.sza.fastmediasorter.data.repository.settings.SftpRendezvousIdentityStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryListing
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryRules
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import com.sza.fastmediasorter.domain.model.isFreshAt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The account directory of contract DEVICE-EXCHANGE as one listing: every held entry's server, live through
 * `subscribe`, and the Drive channel, polled (section 8.1). The upstream is shared only while at least one
 * directory surface collects it (`WhileSubscribed(0, 0)`), so a closed surface holds no server stream (S4116
 * strategic 3.2) and concurrent surfaces on the same screen share one control stream per entry instead of
 * evicting each other on the server.
 */
@Singleton
class ExchangeDirectoryRepository internal constructor(
    private val accounts: DeviceExchangeAccountRepository,
    private val watcher: DeviceExchangeDirectoryWatcher,
    private val drive: GoogleDriveSftpRendezvousDataSource,
    private val driveIds: SftpRendezvousIdentityStore,
    private val sealed: ExchangeSealedContentOpener,
    scope: CoroutineScope,
    reconnect: DirectoryReconnectTrigger = DirectoryReconnectTrigger(),
    private val circleChanges: Flow<String> = emptyFlow(),
) {

    @Inject
    constructor(
        accounts: DeviceExchangeAccountRepository,
        watcher: DeviceExchangeDirectoryWatcher,
        drive: GoogleDriveSftpRendezvousDataSource,
        driveIds: SftpRendezvousIdentityStore,
        sealed: ExchangeSealedContentOpener,
        @ApplicationScope scope: CoroutineScope,
        networkStateMonitor: NetworkStateMonitor,
        circleStore: DeviceExchangeCircleStore,
    ) : this(
        accounts = accounts,
        watcher = watcher,
        drive = drive,
        driveIds = driveIds,
        sealed = sealed,
        scope = scope,
        reconnect = DirectoryReconnectTrigger(
            signal = networkStateMonitor.reconnectSignal,
            ensureMonitoring = networkStateMonitor::ensureMonitoring,
        ),
        circleChanges = circleStore.stateChanges,
    )

    internal var nowMs: () -> Long = System::currentTimeMillis

    private val manualRefresh = MutableStateFlow(0L)

    /** Restarts the active shared directory stream once for every current observer. */
    fun refresh() {
        manualRefresh.update { it + 1L }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val sharedSources: SharedFlow<RawDirectorySnapshot> =
        combine(accounts.entries, reconnect.signal, manualRefresh) { entries, _, _ -> entries }
            .onStart { reconnect.ensureMonitoring() }
            .flatMapLatest { entries ->
                val liveEntries = entries.filter(DeviceExchangeAccountEntry::isLive)
                val sources: List<Flow<SourceAnswer>> = liveEntries.map(::serverSource) + driveSource()
                combine(sources) { answered -> RawDirectorySnapshot(liveEntries, answered.toList()) }
            }
            .shareIn(
                scope = scope,
                started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 0L, replayExpirationMillis = 0L),
                replay = 1,
            )

    /** [playableModes] are the `LIVE-BROADCAST` modes this build plays; any other broadcast is marked unsupported. */
    fun observe(playableModes: Set<String>): Flow<ExchangeDirectoryListing> =
        sharedSources.map { snapshot ->
            val own = snapshot.entries.mapTo(HashSet()) { it.deviceId } + driveIds.deviceId()
            listing(snapshot.answered, own, playableModes)
        }

    /**
     * S4392: watches the directory for all devices of the account, keeping this device's own broadcasts
     * in the listing so they can be surfaced in the streams "Own" group.
     */
    fun observeAllBroadcasts(playableModes: Set<String>): Flow<ExchangeDirectoryListing> =
        sharedSources.map { snapshot ->
            listing(snapshot.answered, emptySet(), playableModes)
        }

    private fun listing(
        answered: List<SourceAnswer>,
        ownDeviceIds: Set<String>,
        playableModes: Set<String>,
    ): ExchangeDirectoryListing {
        val ready = answered.mapNotNull { (it as? SourceAnswer.Ready)?.source }
        return ExchangeDirectoryRules.listing(
            servers = ready.filter { it.key != ExchangeDirectorySource.DRIVE_SOURCE },
            drive = ready.firstOrNull { it.key == ExchangeDirectorySource.DRIVE_SOURCE },
            ownDeviceIds = ownDeviceIds,
            playableModes = playableModes,
        ).copy(pending = answered.any { it is SourceAnswer.Pending })
    }

    // A stream that ends cleanly - the producer took the control stream back - leaves its last directory in place.
    // Transient transport I/O errors mark the source unreachable and retry with bounded backoff; a network-change
    // signal or explicit refresh restarts flatMapLatest immediately.
    private fun serverSource(entry: DeviceExchangeAccountEntry): Flow<SourceAnswer> = flow {
        emit(SourceAnswer.Pending)
        var backoffMs = INITIAL_RETRY_MS
        while (currentCoroutineContext().isActive) {
            try {
                reopenOnCircleChange(entry, watcher.watch(entry)).collect { delivered ->
                    backoffMs = INITIAL_RETRY_MS
                    accounts.recordAnswered(entry.identity)
                    val directory = sealed.open(entry, delivered)
                    emit(
                        SourceAnswer.Ready(
                            ExchangeDirectorySource(
                                entry.identity,
                                directory.devices,
                                directory.resources,
                                directory.broadcasts,
                            )
                        )
                    )
                }
                return@flow
            } catch (_: DeviceExchangeNotEnrolledException) {
                Timber.i("ExchangeDirectoryRepository: skipping unenrolled account entry")
                emit(SourceAnswer.Absent)
                return@flow
            } catch (failure: IOException) {
                Timber.i(
                    "ExchangeDirectoryRepository: a server is not reachable (%s)",
                    failure.javaClass.simpleName,
                )
                emit(SourceAnswer.Ready(ExchangeDirectorySource.unreachable(entry.identity)))
                if (isPermanentFailure(failure)) return@flow
                delay(backoffMs)
                backoffMs = (backoffMs * RETRY_MULTIPLIER).coerceAtMost(MAX_RETRY_MS)
            }
        }
    }

    // Re-emits the latest directory snapshot when circle membership or epoch rotates for [entry], so
    // ExchangeSealedContentOpener immediately re-evaluates circle.tag and sealedAccess without a TLS reconnect.
    private fun reopenOnCircleChange(
        entry: DeviceExchangeAccountEntry,
        upstream: Flow<DeviceExchangeDirectory>,
    ): Flow<DeviceExchangeDirectory> = channelFlow {
        val latest = AtomicReference<DeviceExchangeDirectory?>(null)
        val reopenJob = launch {
            circleChanges
                .filter { it == entry.deviceId }
                .collect { latest.get()?.let { send(it) } }
        }
        try {
            upstream.collect { delivered ->
                latest.set(delivered)
                send(delivered)
            }
        } finally {
            reopenJob.cancel()
        }
    }

    private fun isPermanentFailure(failure: IOException): Boolean =
        failure is DeviceExchangeRefusedException ||
            failure is DeviceExchangeNotEnrolledException ||
            failure is ExchangeCertificateChangedException ||
            failure is ExchangeCertificateUntrustedException

    // No Google sign-in keeps DRIVE_SOURCE out of listedSources (so existing Drive attachments stay unavailable,
    // never gone) without marking it an unreachable server.
    private fun driveSource(): Flow<SourceAnswer> = flow {
        emit(SourceAnswer.Pending)
        while (true) {
            val snapshot = drive.snapshot()
            val now = nowMs()
            emit(
                snapshot.fold(
                    onSuccess = { held ->
                        SourceAnswer.Ready(
                            ExchangeDirectorySource(
                                key = ExchangeDirectorySource.DRIVE_SOURCE,
                                // An expired device record no longer vouches for presence (amendment 0.12 C).
                                devices = held.devices
                                    .filter { it.record.isFreshAt(now, it.modifiedMs) }
                                    .map { it.record },
                                resources = held.resources.map { it.record },
                                broadcasts = emptyList(),
                            )
                        )
                    },
                    onFailure = { error ->
                        if (isDriveAuthAbsent(error)) {
                            SourceAnswer.Absent
                        } else {
                            SourceAnswer.Ready(
                                ExchangeDirectorySource.unreachable(ExchangeDirectorySource.DRIVE_SOURCE)
                            )
                        }
                    },
                )
            )
            delay(DRIVE_POLL_INTERVAL_MS)
        }
    }

    private fun isDriveAuthAbsent(error: Throwable): Boolean =
        generateSequence(error) { it.cause }
            .any { it is DriveAppDataFailure.AuthRequired || it is DriveAppDataFailure.ConsentRequired }

    private sealed interface SourceAnswer {
        data object Pending : SourceAnswer
        data object Absent : SourceAnswer
        data class Ready(val source: ExchangeDirectorySource) : SourceAnswer
    }

    private class RawDirectorySnapshot(
        val entries: List<DeviceExchangeAccountEntry>,
        val answered: List<SourceAnswer>,
    )

    internal class DirectoryReconnectTrigger(
        val signal: StateFlow<Long> = NO_SIGNAL,
        val ensureMonitoring: () -> Unit = {},
    )

    companion object {
        const val DRIVE_POLL_INTERVAL_MS = 2 * 60 * 1_000L
        internal const val INITIAL_RETRY_MS = 3_000L
        private const val MAX_RETRY_MS = 30_000L
        private const val RETRY_MULTIPLIER = 2L
        private val NO_SIGNAL: StateFlow<Long> = MutableStateFlow(0L)
    }
}
