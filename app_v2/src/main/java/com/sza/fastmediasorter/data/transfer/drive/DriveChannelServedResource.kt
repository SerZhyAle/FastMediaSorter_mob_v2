package com.sza.fastmediasorter.data.transfer.drive

import android.content.Context
import android.os.Build
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.cloud.GoogleDriveSftpRendezvousDataSource
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.sftp.server.OfferedStorageManager
import com.sza.fastmediasorter.data.remote.sftp.server.SftpServedRoots
import com.sza.fastmediasorter.data.remote.sftp.server.SftpServerNode
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.data.repository.settings.SftpServerSettingsStore
import com.sza.fastmediasorter.domain.model.SftpServerConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** S4231: what this device may serve for one requested resource (contract DEVICE-EXCHANGE item CO). */
sealed interface ServedResource {

    /** Not published on Drive, the server off, or a platform without the SAF server (below API 26). */
    data object Unavailable : ServedResource

    /** The root carries `protection`; Drive packets carry no PIN proof in this version. */
    data object PinRequired : ServedResource

    /** The roots the live server serves, the same namespace an SFTP client sees. */
    data class Served(val roots: List<SftpServerNode>) : ServedResource
}

/**
 * S4231: answers "may this device serve [ServedResource] for a resource id" from the same two facts the live
 * server stands on - the server's own settings (or P10a offered storages in personal mode) and the resource
 * record this device published on Drive.
 */
@Singleton
class DriveChannelServedResource @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val serverSettings: SftpServerSettingsStore,
    private val records: GoogleDriveSftpRendezvousDataSource,
    private val offeredStorageManager: OfferedStorageManager,
    private val accountStore: DeviceExchangeAccountStore,
    private val circleStore: DeviceExchangeCircleStore,
) {

    suspend fun resolve(resourceId: String, selfDeviceId: String): ServedResource {
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        val config = if (supported) serverSettings.snapshot() else null
        val personalMode = if (supported) isPersonalModeActive(selfDeviceId) else false
        val record = if (config != null && (config.enabled || personalMode)) {
            records.snapshot().getOrNull()?.resources
                ?.firstOrNull { it.record.resourceId == resourceId && it.record.deviceId == selfDeviceId }
                ?.record
        } else {
            null
        }
        return when {
            record == null -> ServedResource.Unavailable
            record.pinProtected -> ServedResource.PinRequired
            else -> resolveRoots(requireNotNull(config), personalMode)
        }
    }

    private suspend fun resolveRoots(
        config: SftpServerConfig,
        personalMode: Boolean,
    ): ServedResource {
        val roots = if (personalMode) {
            offeredStorageManager.seedPreLinkSharesIfNeeded()
            SftpServedRoots.resolveOffered(
                context = context,
                entries = offeredStorageManager.entries,
                confinement = offeredStorageManager.pathConfinement(),
            ).map { it.node }
        } else {
            SftpServedRoots.resolve(context, config.rootUris).map { it.second }
        }
        return if (roots.isEmpty()) ServedResource.Unavailable else ServedResource.Served(roots)
    }

    private suspend fun isPersonalModeActive(selfDeviceId: String): Boolean {
        val directState = circleStore.state(selfDeviceId)
        val directPersonal = directState.mode == CircleMode.PERSONAL && directState.identity != null
        val outgoingPersonal = !directPersonal &&
            accountStore.outgoing()?.takeIf { it.mayProduce }?.let { entry ->
                circleStore.state(entry.deviceId).let { it.mode == CircleMode.PERSONAL && it.identity != null }
            } == true
        return directPersonal || outgoingPersonal || accountStore.snapshot().any { entry ->
            entry.mayProduce && circleStore.state(entry.deviceId).let {
                it.mode == CircleMode.PERSONAL && it.identity != null
            }
        }
    }
}
