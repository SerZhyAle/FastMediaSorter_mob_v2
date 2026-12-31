package com.sza.fastmediasorter.domain.exchange

import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLiveControlAccess
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLiveControlRouter
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.remote.exchange.LiveControlLookup
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRandom
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleResponderEngine
import kotlinx.coroutines.flow.Flow
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles one incoming `schedule-request` frame (`DEVICE-EXCHANGE` 1.15 items `FQ` and `FR`):
 * opens the box under `schedule:<requestId>`, authenticates the requester solely by `opened.from`
 * and its trusted key (ignoring the clear `fromDeviceId`), resolves the account directory without
 * opening a competing socket, delegates to [RemoteScheduleResponderEngine], and seals the answer
 * under `schedule-result:<requestId>` to `opened.from`.
 */
@Singleton
class RemoteScheduleAnswerManager internal constructor(
    private val engine: RemoteScheduleResponderEngine,
    private val directoryOf: suspend (DeviceExchangeAccountEntry) -> DeviceExchangeDirectory,
    private val random: E2eRandom,
) {

    @Inject
    constructor(
        engine: RemoteScheduleResponderEngine,
        tunnel: SftpServerTunnelManager,
        liveControl: ExchangeLiveControlRouter,
    ) : this(
        engine = engine,
        directoryOf = { entry -> resolveDirectory(entry, tunnel, liveControl) },
        random = E2eRandom.secure,
    )

    suspend fun answer(
        entry: DeviceExchangeAccountEntry,
        envelope: DeviceExchangeEnvelope,
        sealing: suspend () -> ExchangeSealing,
        disconnectSignal: Flow<Unit>,
    ): DeviceExchangeEnvelope? {
        val requestId = envelope.string(KEY_REQUEST_ID)?.takeIf(REQUEST_ID::matches)
        val current = sealing()
        val self = current.self
        val opened = if (requestId != null && self != null) {
            val context = E2eSealedBox.scheduleContext(requestId)
            E2eSealedBox.open(envelope.members.get(KEY_BOX), context, self, current::trusts) as? E2eOpenResult.Opened
        } else {
            null
        }
        return if (opened == null || requestId == null || self == null) {
            Timber.w("RemoteScheduleAnswerManager: sealed-failed on incoming schedule-request")
            null
        } else {
            val directory = directoryOf(entry)
            val requesterName = directory.devices
                .firstOrNull { it.deviceId == opened.from }
                ?.deviceName
                ?.takeIf { it.isNotBlank() }
                ?: opened.from
            val response = engine.handle(
                entry = entry,
                directory = directory,
                requesterId = opened.from,
                requesterName = requesterName,
                requestId = requestId,
                payload = opened.payload,
                disconnectSignal = disconnectSignal,
            )
            response?.let { clear ->
                val box = E2eSealedBox.seal(
                    clear,
                    E2eSealedBox.scheduleResultContext(requestId),
                    self,
                    listOf(E2eRecipient(opened.from, opened.fromKey)),
                    random,
                )
                DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SCHEDULE_RESULT) {
                    addProperty(KEY_TO_DEVICE_ID, opened.from)
                    addProperty(KEY_REQUEST_ID, requestId)
                    add(KEY_BOX, box)
                }
            }
        }
    }

    companion object {
        const val KEY_REQUEST_ID = "requestId"
        const val KEY_BOX = "box"
        const val KEY_TO_DEVICE_ID = "toDeviceId"

        private val REQUEST_ID = Regex("[A-Za-z0-9_-]{1,64}")
        private val EMPTY_DIRECTORY = DeviceExchangeDirectory(0L, emptyList(), emptyList(), emptyList())
        private val DIRECTORY_ANSWERS = setOf(
            DeviceExchangeEnvelope.TYPE_DIRECTORY,
            DeviceExchangeEnvelope.TYPE_REFUSED,
        )

        private suspend fun resolveDirectory(
            entry: DeviceExchangeAccountEntry,
            tunnel: SftpServerTunnelManager,
            liveControl: ExchangeLiveControlAccess,
        ): DeviceExchangeDirectory {
            val cached = tunnel.liveDirectory.value?.takeIf { it.identity == entry.identity }?.directory
            if (cached != null) return cached
            val live = (liveControl.lookup(entry.identity) as? LiveControlLookup.Live)?.stream
            val fetched = if (live != null) {
                try {
                    live.request(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST), DIRECTORY_ANSWERS)
                        .takeIf { it.type == DeviceExchangeEnvelope.TYPE_DIRECTORY }
                        ?.let(DeviceExchangeDirectory::from)
                } catch (e: IOException) {
                    Timber.i(e, "RemoteScheduleAnswerManager: directory fetch failed on live stream")
                    null
                }
            } else {
                null
            }
            return fetched ?: EMPTY_DIRECTORY
        }
    }
}
