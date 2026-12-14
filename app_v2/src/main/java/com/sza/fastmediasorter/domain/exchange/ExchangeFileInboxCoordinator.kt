package com.sza.fastmediasorter.domain.exchange

import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.usecase.exchange.ReceiveExchangeFilesUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Triggers `file-inbox` sync (`DEVICE-EXCHANGE` 1.36 item HV) when an exchange control stream connects
 * (`TYPE_WELCOME`), when the server pushes `file-arrived`, and on a periodic fallback sweep.
 * Concurrent triggers for the same account entry are coalesced.
 */
@Singleton
class ExchangeFileInboxCoordinator internal constructor(
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    private val accounts: DeviceExchangeAccountRepository,
    private val receiveFiles: ReceiveExchangeFilesUseCase,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val syncIntervalMs: Long,
) {

    @Inject
    constructor(
        tunnel: SftpServerTunnelManager,
        receivers: ExchangeReceiverControlStreams,
        accounts: DeviceExchangeAccountRepository,
        receiveFiles: ReceiveExchangeFilesUseCase,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        tunnel = tunnel,
        receivers = receivers,
        accounts = accounts,
        receiveFiles = receiveFiles,
        scope = scope,
        ioDispatcher = ioDispatcher,
        syncIntervalMs = PERIODIC_SYNC_MS,
    )

    private val started = AtomicBoolean(false)
    private val queuedIdentities = ConcurrentHashMap.newKeySet<String>()
    private val pending = Channel<DeviceExchangeAccountEntry>(Channel.UNLIMITED)

    /** Idempotent: a second call adds no extra collectors or periodic loop. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch(ioDispatcher) { tunnel.controlEvents.collect { onControl(null, it) } }
        scope.launch(ioDispatcher) { receivers.events.collect { onControl(it.entry, it.envelope) } }
        scope.launch(ioDispatcher) { pending.receiveAsFlow().collect(::drainEntry) }
        scope.launch(ioDispatcher) { periodicLoop() }
    }

    private fun onControl(origin: DeviceExchangeAccountEntry?, envelope: DeviceExchangeEnvelope) {
        if (envelope.type !in TRIGGERS) return
        val entry = origin ?: tunnel.liveEntry ?: return
        val eligible = envelope.type == DeviceExchangeEnvelope.TYPE_FILE_ARRIVED || isEligibleOnConnect(entry)
        if (eligible) enqueue(entry)
    }

    private suspend fun periodicLoop() {
        while (currentCoroutineContext().isActive) {
            delay(syncIntervalMs)
            runCatching { accounts.entries.first() }
                .onFailure { it.rethrowIfCancellation() }
                .getOrNull()
                ?.filter(::isEligibleOnConnect)
                ?.forEach(::enqueue)
        }
    }

    private fun isEligibleOnConnect(entry: DeviceExchangeAccountEntry): Boolean =
        entry.accountKind != DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST &&
            (entry.features == null || entry.takesPartInFiles)

    private fun enqueue(entry: DeviceExchangeAccountEntry) {
        if (queuedIdentities.add(entry.identity)) {
            pending.trySend(entry)
        }
    }

    private suspend fun drainEntry(entry: DeviceExchangeAccountEntry) {
        queuedIdentities.remove(entry.identity)
        try {
            receiveFiles(entry)
        } catch (e: IOException) {
            Timber.w(e, "ExchangeFileInboxCoordinator: file inbox sync failed")
        }
    }

    private companion object {
        val PERIODIC_SYNC_MS = TimeUnit.MINUTES.toMillis(15)
        val TRIGGERS = setOf(
            DeviceExchangeEnvelope.TYPE_WELCOME,
            DeviceExchangeEnvelope.TYPE_FILE_ARRIVED,
        )
    }
}
