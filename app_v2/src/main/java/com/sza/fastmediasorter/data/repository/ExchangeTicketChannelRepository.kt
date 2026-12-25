package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTicketClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeWireException
import com.sza.fastmediasorter.data.remote.exchange.ExchangeClipboardAnswer
import com.sza.fastmediasorter.data.remote.exchange.ExchangeClipboardKeySource
import com.sza.fastmediasorter.data.remote.exchange.ExchangeClipboardKeys
import com.sza.fastmediasorter.data.remote.exchange.ExchangeTicketOutcome
import com.sza.fastmediasorter.data.remote.exchange.ExchangeTicketProjectsResult
import com.sza.fastmediasorter.data.remote.exchange.ExchangeTicketPutResult
import com.sza.fastmediasorter.data.remote.exchange.ExchangeTicketState
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.repository.TicketChannelPutOutcome
import com.sza.fastmediasorter.domain.repository.TicketChannelRemote
import com.sza.fastmediasorter.domain.repository.TicketChannelResultOutcome
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S4806: implements [TicketChannelRemote] over [DeviceExchangeTicketClient] for the active exchange account
 * entry that takes part in `tickets`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ExchangeTicketChannelRepository @Inject constructor(
    private val client: DeviceExchangeTicketClient,
    private val accounts: DeviceExchangeAccountRepository,
    private val e2e: ExchangeE2eRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : TicketChannelRemote {

    private val statusRefresh = MutableStateFlow(0L)
    private val inspectMutex = Mutex()
    private var cachedEntry: DeviceExchangeAccountEntry? = null
    private var cachedGeneration: Long = -1L
    private var cachedStatus: TicketDirectChannelStatus? = null

    override val status: Flow<TicketDirectChannelStatus> = combine(
        accounts.ticketEntry().distinctUntilChanged(),
        statusRefresh,
    ) { entry, generation -> entry to generation }
        .flatMapLatest { (entry, generation) ->
            if (entry == null) {
                flowOf<TicketDirectChannelStatus>(TicketDirectChannelStatus.NotConfigured)
            } else {
                flow { emit(inspectChannel(entry, generation)) }
            }
        }.distinctUntilChanged()

    override suspend fun refreshStatus() {
        statusRefresh.update { it + 1L }
    }

    override val available: Flow<Boolean> =
        status.map { it is TicketDirectChannelStatus.Ready }.distinctUntilChanged()

    override suspend fun currentAccountIdentity(): String? = accounts.ticketEntry().first()?.identity

    override suspend fun put(
        packetFolder: File,
        manifestBytes: ByteArray,
        accountIdentity: String?,
        onProgress: ((Long, Long) -> Unit)?,
    ): TicketChannelPutOutcome {
        val entry = resolveEntry(accountIdentity) ?: return TicketChannelPutOutcome.NotOffered
        return try {
            val outcome = remembered(entry) {
                client.put(entry, packetFolder, manifestBytes, keysOf(entry), onProgress)
            }
            when (outcome) {
                ExchangeTicketOutcome.NotOffered -> TicketChannelPutOutcome.NotOffered
                ExchangeTicketOutcome.Guest -> TicketChannelPutOutcome.Guest
                ExchangeTicketOutcome.NotSealed -> TicketChannelPutOutcome.NotSealed
                is ExchangeTicketOutcome.Done -> mapPutResult(outcome.value)
            }
        } catch (error: DeviceExchangeWireException) {
            Timber.w(error, "Direct ticket put was not answered as expected")
            TicketChannelPutOutcome.Refused(error.message ?: error.javaClass.simpleName)
        } catch (error: IOException) {
            Timber.w(error, "Direct ticket put failed")
            TicketChannelPutOutcome.Unavailable(error.message ?: error.javaClass.simpleName)
        }
    }

    override suspend fun readResult(packetId: String, accountIdentity: String?): TicketChannelResultOutcome {
        val entry = resolveEntry(accountIdentity) ?: return TicketChannelResultOutcome.Unavailable
        return try {
            when (val outcome = remembered(entry) { client.readResult(entry, packetId, keysOf(entry)) }) {
                ExchangeTicketOutcome.NotOffered,
                ExchangeTicketOutcome.Guest,
                ExchangeTicketOutcome.NotSealed -> TicketChannelResultOutcome.Unavailable
                is ExchangeTicketOutcome.Done -> mapState(outcome.value)
            }
        } catch (error: IOException) {
            Timber.w(error, "Direct ticket verdict read failed")
            TicketChannelResultOutcome.Unavailable
        }
    }

    private suspend fun resolveEntry(accountIdentity: String?): DeviceExchangeAccountEntry? =
        if (accountIdentity == null) {
            accounts.ticketEntry().first()
        } else {
            accounts.entryByIdentity(accountIdentity)?.takeIf { it.takesPartInTickets }
        }

    override suspend fun readProjects(): List<TicketProject>? {
        val entry = accounts.ticketEntry().first() ?: return null
        return try {
            when (val outcome = remembered(entry) { client.readProjects(entry, keysOf(entry)) }) {
                is ExchangeTicketOutcome.Done -> (outcome.value as? ExchangeTicketProjectsResult.Projects)?.projects
                else -> null
            }
        } catch (error: IOException) {
            Timber.w(error, "Direct ticket project list read failed")
            null
        }
    }

    private suspend fun inspectChannel(
        entry: DeviceExchangeAccountEntry,
        generation: Long,
    ): TicketDirectChannelStatus = withContext(ioDispatcher) {
        inspectMutex.withLock {
            val cached = cachedStatus
            if (cached != null && cachedEntry == entry && cachedGeneration == generation) {
                return@withLock cached
            }
            val inspected = runCatching {
                val directory = accounts.directory(entry)
                val sealing = e2e.sealing(entry, directory.devices)
                if (sealing.self == null) {
                    TicketDirectChannelStatus.NoReceiver
                } else {
                    val recipientIds = sealing.recipients.map { it.deviceId }.toSet()
                    val receivers = directory.devices.filter { device ->
                        device.deviceId != entry.deviceId &&
                            DeviceExchangeEnrollment.ROLE_TICKET_INBOX in device.roles &&
                            device.deviceId in recipientIds
                    }
                    if (receivers.isEmpty()) {
                        TicketDirectChannelStatus.NoReceiver
                    } else {
                        val byStatusAndName = compareBy<SftpRendezvousDevice>(
                            { !it.isOnline },
                            { it.deviceName.lowercase() },
                        )
                        val names = receivers
                            .sortedWith(byStatusAndName)
                            .map { it.deviceName.trim() }
                            .filter { it.isNotEmpty() }
                            .distinct()
                        TicketDirectChannelStatus.Ready(names)
                    }
                }
            }.getOrElse { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Could not verify ticket-inbox receiver availability")
                TicketDirectChannelStatus.Unreachable
            }
            if (inspected !is TicketDirectChannelStatus.Unreachable) {
                cachedEntry = entry
                cachedGeneration = generation
                cachedStatus = inspected
            } else if (cachedEntry == entry && cachedGeneration == generation) {
                cachedStatus = null
            }
            inspected
        }
    }

    private fun mapPutResult(result: ExchangeTicketPutResult): TicketChannelPutOutcome = when (result) {
        is ExchangeTicketPutResult.Stored -> TicketChannelPutOutcome.Stored(result.storedAt)
        ExchangeTicketPutResult.NoReceiver -> TicketChannelPutOutcome.NoReceiver
        is ExchangeTicketPutResult.Refused -> when (result.reason) {
            DeviceExchangeEnvelope.REASON_DUPLICATE -> TicketChannelPutOutcome.Duplicate
            DeviceExchangeEnvelope.REASON_NO_RECEIVER -> TicketChannelPutOutcome.NoReceiver
            DeviceExchangeEnvelope.REASON_LIMIT_REACHED -> TicketChannelPutOutcome.LimitReached
            DeviceExchangeEnvelope.REASON_CAPACITY -> TicketChannelPutOutcome.Capacity
            DeviceExchangeEnvelope.REASON_NOT_PERMITTED -> TicketChannelPutOutcome.Guest
            else -> TicketChannelPutOutcome.Refused(result.reason)
        }
    }

    private fun mapState(state: ExchangeTicketState): TicketChannelResultOutcome = when (state) {
        ExchangeTicketState.Stored -> TicketChannelResultOutcome.Stored
        ExchangeTicketState.Received -> TicketChannelResultOutcome.Received
        is ExchangeTicketState.Answered -> TicketChannelResultOutcome.Answered(state.result)
        is ExchangeTicketState.RefusedVerdict -> TicketChannelResultOutcome.Refused(state.refusal)
        ExchangeTicketState.NotFound -> TicketChannelResultOutcome.NotFound
        ExchangeTicketState.Unopened,
        ExchangeTicketState.Unavailable -> TicketChannelResultOutcome.Unavailable
    }

    private fun keysOf(entry: DeviceExchangeAccountEntry) = ExchangeClipboardKeySource { devices ->
        val sealing = e2e.sealing(entry, devices)
        sealing.self?.let { self -> ExchangeClipboardKeys(self, sealing.recipients, sealing::trusts) }
    }

    private suspend fun <T> remembered(
        entry: DeviceExchangeAccountEntry,
        call: suspend () -> ExchangeClipboardAnswer<T>,
    ): T {
        val answer = withContext(ioDispatcher) { call() }
        accounts.rememberWelcome(entry, answer.welcome)
        return answer.result
    }
}
