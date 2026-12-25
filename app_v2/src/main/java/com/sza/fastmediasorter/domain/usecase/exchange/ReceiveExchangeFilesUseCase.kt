package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.core.notification.ExchangeFileInboxNotifier
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeFileAckResult
import com.sza.fastmediasorter.data.remote.exchange.ExchangeFileInboxOutcome
import com.sza.fastmediasorter.data.remote.exchange.ExchangeFileListResult
import com.sza.fastmediasorter.data.remote.exchange.ExchangeFileReceiveResult
import com.sza.fastmediasorter.data.remote.exchange.ExchangeFileTransferCodec
import com.sza.fastmediasorter.data.remote.exchange.ExchangePendingFileTransfer
import com.sza.fastmediasorter.data.repository.ExchangeFileInboxRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Drains pending sealed `file-inbox` transfers for one [DeviceExchangeAccountEntry], acknowledging
 * (`file-ack`) and notifying only after all files of a transfer are verified and placed on disk (item HX).
 */
@Singleton
class ReceiveExchangeFilesUseCase @Inject constructor(
    private val repository: ExchangeFileInboxRepository,
    private val notifier: ExchangeFileInboxNotifier,
) {

    private val entryLocks = ConcurrentHashMap<String, Mutex>()

    suspend operator fun invoke(entry: DeviceExchangeAccountEntry): Int {
        val lock = entryLocks.getOrPut(entry.identity) { Mutex() }
        return lock.withLock {
            when (val listed = repository.listPending(entry)) {
                is ExchangeFileInboxOutcome.Done -> when (val queue = listed.value) {
                    is ExchangeFileListResult.Queue -> queue.records.count { record -> receiveOne(entry, record) }
                    is ExchangeFileListResult.Refused -> {
                        Timber.i("ReceiveExchangeFilesUseCase: file-list refused (%s)", queue.reason)
                        if (queue.reason == DeviceExchangeEnvelope.REASON_NOT_PERMITTED) {
                            RESULT_NOT_PERMITTED
                        } else {
                            0
                        }
                    }
                }
                ExchangeFileInboxOutcome.NotOffered,
                ExchangeFileInboxOutcome.Guest,
                ExchangeFileInboxOutcome.NotSealed -> 0
            }
        }
    }

    private suspend fun receiveOne(
        entry: DeviceExchangeAccountEntry,
        record: ExchangePendingFileTransfer,
    ): Boolean {
        val tag = ExchangeFileTransferCodec.shortTransferTag(record.transferId)
        val outcome = repository.fetchAndPlace(entry, record.transferId, record.sourceDeviceId)
        val received = (outcome as? ExchangeFileInboxOutcome.Done)?.value as? ExchangeFileReceiveResult.Received
        return if (received == null) {
            logNotReceived(tag, outcome)
            false
        } else {
            ackAndNotify(entry, tag, received)
            true
        }
    }

    private suspend fun ackAndNotify(
        entry: DeviceExchangeAccountEntry,
        tag: String,
        received: ExchangeFileReceiveResult.Received,
    ) {
        when (val ackOutcome = repository.ack(entry, received.transferId)) {
            is ExchangeFileInboxOutcome.Done -> when (val ack = ackOutcome.value) {
                is ExchangeFileAckResult.Acknowledged ->
                    Timber.i("ReceiveExchangeFilesUseCase: file-ack ok id=%s", tag)
                is ExchangeFileAckResult.Refused ->
                    Timber.w("ReceiveExchangeFilesUseCase: file-ack refused id=%s (%s)", tag, ack.reason)
            }
            else -> Timber.w("ReceiveExchangeFilesUseCase: file-ack gated id=%s", tag)
        }
        notifier.notifyReceived(received.transferId, received.sourceDeviceName, received.fileNames)
    }

    private fun logNotReceived(tag: String, outcome: ExchangeFileInboxOutcome<ExchangeFileReceiveResult>) {
        if (outcome is ExchangeFileInboxOutcome.Done) {
            when (val value = outcome.value) {
                is ExchangeFileReceiveResult.SealedFailed ->
                    Timber.w("ReceiveExchangeFilesUseCase: sealed-failed id=%s (%s)", tag, value.reason)
                is ExchangeFileReceiveResult.Refused ->
                    Timber.i("ReceiveExchangeFilesUseCase: file-get refused id=%s (%s)", tag, value.reason)
                is ExchangeFileReceiveResult.Received -> Unit
            }
        }
    }

    companion object {
        /** Returned by [invoke] when the server refuses `file-list` with `not-permitted`. */
        const val RESULT_NOT_PERMITTED = -1
    }
}
