package com.sza.fastmediasorter.data.remote.sftp.anywhere

import android.content.Context
import android.os.Build
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.sftp.server.OfferedStorageManager
import com.sza.fastmediasorter.data.remote.sftp.server.SftpServedRoots
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.data.repository.settings.SftpServerSettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves the user-visible share name published in `sftp-share` records (DEVICE-EXCHANGE 6.2) from the
 * P10a offered storages (in personal mode) or shared folders picked in settings (in strict mode), falling
 * back to the device model only when no folder name resolves.
 */
@Singleton
class SftpShareNameResolver @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val serverSettings: SftpServerSettingsStore,
    private val accountStore: DeviceExchangeAccountStore,
    private val circleStore: DeviceExchangeCircleStore,
    private val offeredStorageManager: OfferedStorageManager,
) {
    suspend fun resolve(): String {
        val outgoing = accountStore.outgoing()
        val outgoingPersonal = outgoing != null &&
            outgoing.mayProduce &&
            circleStore.state(outgoing.deviceId).let { it.mode == CircleMode.PERSONAL && it.identity != null }
        val personalMode = outgoingPersonal || accountStore.snapshot().any { entry ->
            entry.mayProduce && circleStore.state(entry.deviceId).let {
                it.mode == CircleMode.PERSONAL && it.identity != null
            }
        }
        val resolved = if (personalMode) {
            SftpServedRoots.displayNameForOffered(offeredStorageManager.entries)
        } else {
            SftpServedRoots.displayName(context, serverSettings.snapshot().rootUris)
        }
        return resolved ?: Build.MODEL.orEmpty()
    }
}
