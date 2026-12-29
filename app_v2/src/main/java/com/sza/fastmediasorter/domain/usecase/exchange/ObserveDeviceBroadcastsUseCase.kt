package com.sza.fastmediasorter.domain.usecase.exchange

import com.google.gson.JsonParser
import com.sza.fastmediasorter.broadcast.BroadcastMode
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.ExchangeDirectoryRepository
import com.sza.fastmediasorter.domain.model.ExchangeDeviceBroadcast
import com.sza.fastmediasorter.domain.model.ExchangeDeviceBroadcasts
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryListing
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * The broadcasts half of the account directory for the streams list (S4116 strategic 6.3, phase 07). Watching it
 * holds a server stream per entry, so the caller collects only while the section is open (strategic 3.2).
 */
class ObserveDeviceBroadcastsUseCase @Inject constructor(
    private val accounts: DeviceExchangeAccountRepository,
    private val directory: ExchangeDirectoryRepository,
) {

    /** True while at least one exchange entry is held; without one the section is not offered (section 9.7). */
    fun hasAccount(): Flow<Boolean> = accounts.entries.map { it.isNotEmpty() }.distinctUntilChanged()

    operator fun invoke(): Flow<ExchangeDeviceBroadcasts> = directory.observe(PLAYABLE_MODES).map(::toBroadcasts)

    companion object {

        private const val KEY_TITLE = "title"

        // The streams player plays every LIVE-BROADCAST mode; this section exists only where it is built in.
        private val PLAYABLE_MODES = BroadcastMode.entries.mapTo(HashSet()) { it.name }

        /**
         * Prefers the descriptor's own human-facing title over the outer directory record title so the name
         * shown in the list matches what direct playback and channel import use (even when an older producer
         * puts a technical capture source name in the outer record).
         */
        internal fun resolveTitle(recordTitle: String?, descriptorJson: String): String? {
            val descriptorTitle = runCatching {
                JsonParser.parseString(descriptorJson)
                    .takeIf { it.isJsonObject }
                    ?.asJsonObject
                    ?.get(KEY_TITLE)
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }.getOrNull()
            return descriptorTitle ?: recordTitle?.trim()?.takeIf { it.isNotEmpty() }
        }

        fun toBroadcasts(listing: ExchangeDirectoryListing) = ExchangeDeviceBroadcasts(
            items = listing.devices.flatMap { device ->
                // Item CI: every broadcast record of the account is shown. A box that did not open leaves the record
                // keyless, and a keyless sealed broadcast never plays, so it is listed with its reason instead.
                device.broadcasts.map { listed ->
                    ExchangeDeviceBroadcast(
                        broadcastId = listed.record.broadcastId,
                        deviceName = device.device?.deviceName,
                        title = resolveTitle(listed.record.title, listed.record.descriptorJson),
                        mode = listed.record.mode,
                        playable = listed.playable && listed.record.sealIssue == null,
                        descriptorJson = listed.record.descriptorJson,
                        sealNotice = listed.record.sealIssue?.message,
                        entryKey = device.sourceKey,
                        deviceProduct = device.device?.product,
                    )
                }
            }.sortedWith(compareBy({ it.deviceName.orEmpty().lowercase() }, { it.title.orEmpty().lowercase() })),
            pending = listing.pending,
            // DEVICE-EXCHANGE item CL: Drive carries files only, never broadcasts, so an unsigned Drive account
            // must not mark broadcast listings incomplete or suppress directory removal watches.
            incomplete = (listing.unreachableSources - ExchangeDirectorySource.DRIVE_SOURCE).isNotEmpty(),
            listedSources = listing.listedSources,
        )
    }
}
