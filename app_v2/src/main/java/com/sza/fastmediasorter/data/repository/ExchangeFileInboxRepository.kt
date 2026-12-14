package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFileInboxClient
import com.sza.fastmediasorter.data.remote.exchange.ExchangeClipboardAnswer
import com.sza.fastmediasorter.data.remote.exchange.ExchangeClipboardKeySource
import com.sza.fastmediasorter.data.remote.exchange.ExchangeClipboardKeys
import com.sza.fastmediasorter.data.remote.exchange.ExchangeFileAckResult
import com.sza.fastmediasorter.data.remote.exchange.ExchangeFileInboxOutcome
import com.sza.fastmediasorter.data.remote.exchange.ExchangeFileListResult
import com.sza.fastmediasorter.data.remote.exchange.ExchangeFileReceiveResult
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.port.IncomingTransferFileSink
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates `file-inbox` network calls with E2E key trust, incoming file storage, and persisted
 * `welcome` feature flags (`DEVICE-EXCHANGE` 1.36 items HT to HX).
 */
@Singleton
class ExchangeFileInboxRepository @Inject constructor(
    private val client: DeviceExchangeFileInboxClient,
    private val accounts: DeviceExchangeAccountRepository,
    private val e2e: ExchangeE2eRepository,
    private val sink: IncomingTransferFileSink,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    suspend fun listPending(entry: DeviceExchangeAccountEntry): ExchangeFileInboxOutcome<ExchangeFileListResult> =
        remembered(entry) { client.listPending(entry, keysOf(entry)) }

    suspend fun fetchAndPlace(
        entry: DeviceExchangeAccountEntry,
        transferId: String,
        expectedSourceDeviceId: String?,
        onProgress: (Long) -> Unit = {},
    ): ExchangeFileInboxOutcome<ExchangeFileReceiveResult> =
        remembered(entry) {
            client.fetchAndPlace(entry, transferId, expectedSourceDeviceId, keysOf(entry), sink, onProgress)
        }

    suspend fun ack(
        entry: DeviceExchangeAccountEntry,
        transferId: String,
    ): ExchangeFileInboxOutcome<ExchangeFileAckResult> =
        remembered(entry) { client.ack(entry, transferId) }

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
