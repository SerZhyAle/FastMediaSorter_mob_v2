package com.sza.fastmediasorter.data.remote.sftp.anywhere

import android.content.Context
import com.sza.fastmediasorter.core.network.NetworkContextAnalyzer
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.domain.model.CompanionRecoveryChannel
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which recovery channels cannot work right now for a companion resource (S4513). Both channels match the
 * PC by its pinned host key, so an unpinned resource has none to lose. A connection error that does not
 * name a dead channel let an owner wait a month for a reconnect neither channel could deliver.
 *
 * Google Drive recovery is only reported when it can help - not while on Wi-Fi with a LAN-addressed share
 * whose PC simply stopped sharing.
 */
@Singleton
class CompanionRecoveryChannels @Inject constructor(
    @ApplicationContext private val context: Context,
    private val rendezvous: SftpRendezvousDirectory,
    private val networkContextAnalyzer: NetworkContextAnalyzer,
) {

    fun deadChannels(resource: MediaResource): List<CompanionRecoveryChannel> {
        if (resource.type != ResourceType.SFTP || resource.hostKeyFingerprint.isNullOrBlank()) return emptyList()
        return listOfNotNull(
            CompanionRecoveryChannel.LOCAL_NETWORK.takeUnless { PermissionHelper.hasLocalNetworkPermission(context) },
            CompanionRecoveryChannel.GOOGLE_DRIVE.takeIf { canDriveRecoveryHelp(resource) },
        )
    }

    private fun canDriveRecoveryHelp(resource: MediaResource): Boolean = when {
        !rendezvous.needsDriveSignIn -> false
        resource.exchangeAccount == EXCHANGE_ACCOUNT_DRIVE -> true
        !networkContextAnalyzer.hasWifi() -> true
        else -> {
            val primaryHost = networkContextAnalyzer.extractHost(resource.path)
            val hasLocalCandidate = networkContextAnalyzer.isLocalNetworkHost(primaryHost) ||
                resource.altAccessPaths.any { networkContextAnalyzer.isLocalNetworkHost(it.host) }
            !hasLocalCandidate
        }
    }

    private companion object {
        const val EXCHANGE_ACCOUNT_DRIVE = "drive"
    }
}
