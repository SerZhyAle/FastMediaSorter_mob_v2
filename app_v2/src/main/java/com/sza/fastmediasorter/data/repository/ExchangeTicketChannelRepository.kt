package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTicketClient
import com.sza.fastmediasorter.data.remote.exchange.ExchangeClipboardAnswer
import com.sza.fastmediasorter.data.remote.exchange.ExchangeClipboardKeySource
import com.sza.fastmediasorter.data.remote.exchange.ExchangeClipboardKeys
import com.sza.fastmediasorter.data.remote.exchange.ExchangeTicketOutcome
import com.sza.fastmediasorter.data.remote.exchange.ExchangeTicketProjectsResult
import com.sza.fastmediasorter.data.remote.exchange.ExchangeTicketPutResult
import com.sza.fastmediasorter.data.remote.exchange.ExchangeTicketState
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.repository.TicketChannelPutOutcome
import com.sza.fastmediasorter.domain.repository.TicketChannelRemote
import com.sza.fastmediasorter.domain.repository.TicketChannelResultOutcome
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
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

    override val available: Flow<Boolean> = accounts.ticketEntry().flatMapLatest { entry ->
        if (entry == null) {
            flowOf(false)
        } else {
            flow { emit(hasQualifiedReceiver(entry)) }
        }
    }.distinctUntilChanged()

    override suspend fun put(packetFolder: File, manifestBytes: ByteArray): TicketChannelPutOutcome {
        val entry = accounts.ticketEntry().first() ?: return TicketChannelPutOutcome.NotOffered
        return try {
            when (val outcome = remembered(entry) { client.put(entry, packetFolder, manifestBytes, keysOf(entry)) }) {
                ExchangeTicketOutcome.NotOffered -> TicketChannelPutOutcome.NotOffered
                ExchangeTicketOutcome.Guest -> TicketChannelPutOutcome.Guest
                ExchangeTicketOutcome.NotSealed -> TicketChannelPutOutcome.NotSealed
                is ExchangeTicketOutcome.Done -> mapPutResult(outcome.value)
            }
        } catch (error: IOException) {
            Timber.w(error, "Direct ticket put failed")
            TicketChannelPutOutcome.Unavailable(error.message ?: error.javaClass.simpleName)
        }
    }

    override suspend fun readResult(packetId: String): TicketChannelResultOutcome {
        val entry = accounts.ticketEntry().first() ?: return TicketChannelResultOutcome.Unavailable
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

    private suspend fun hasQualifiedReceiver(entry: DeviceExchangeAccountEntry): Boolean =
        withContext(ioDispatcher) {
            runCatching {
                val directory = accounts.directory(entry)
                val sealing = e2e.sealing(entry, directory.devices)
                if (sealing.self == null) {
                    false
                } else {
                    val recipientIds = sealing.recipients.map { it.deviceId }.toSet()
                    directory.devices.any { device ->
                        device.deviceId != entry.deviceId &&
                            DeviceExchangeEnrollment.ROLE_TICKET_INBOX in device.roles &&
                            device.deviceId in recipientIds
                    }
                }
            }.onFailure { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Could not verify ticket-inbox receiver availability")
            }.getOrDefault(false)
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
        ExchangeTicketState.Unopened,
        ExchangeTicketState.NotFound -> TicketChannelResultOutcome.NotFound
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
