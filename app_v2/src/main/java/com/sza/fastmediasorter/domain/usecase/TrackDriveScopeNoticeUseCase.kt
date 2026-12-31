package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.CloudAccountClient
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.local.preferences.BrowseStateDataStore
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.model.MediaResource
import timber.log.Timber
import javax.inject.Inject

/**
 * Tracks the one-time notice that a saved Google Drive resource points at a folder this build is no longer
 * allowed to open.
 *
 * Under app-created-only access Drive refuses to list a foreign folder, but the cloud scanner turns every
 * refused listing into an empty one, so an empty screen cannot tell the two apart; only the folder's own
 * metadata answers "not found". Every other failure counts as "not lost": it has its own message elsewhere
 * and may pass on the next try.
 */
class TrackDriveScopeNoticeUseCase @Inject constructor(
    private val scopePolicy: GoogleDriveScopePolicy,
    private val accountClients: CloudAccountClients,
    private val browseStateDataStore: BrowseStateDataStore
) {

    /** True when [resource] is out of the app's reach and the user has not acknowledged that yet. */
    suspend fun isOwed(resource: MediaResource): Boolean {
        val mayBeForeign = !scopePolicy.supportsArbitraryFolderBrowse &&
            resource.cloudProvider == CloudProvider.GOOGLE_DRIVE
        return mayBeForeign &&
            !browseStateDataStore.isDriveScopeNoticeAcknowledged(resource.id) &&
            isFolderHidden(resource)
    }

    suspend fun acknowledge(resourceId: Long) = browseStateDataStore.acknowledgeDriveScopeNotice(resourceId)

    // Whatever goes wrong here, the listing itself has succeeded: a failed check must not take Browse down.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun isFolderHidden(resource: MediaResource): Boolean = try {
        val acquired = accountClients.acquire(CloudProvider.GOOGLE_DRIVE, resource.credentialsId)
        val metadata = (acquired as? CloudAccountClient.Ready)?.client
            ?.getFileMetadata(resource.cloudFolderId ?: DRIVE_ROOT_ID)
        metadata is CloudResult.Error && metadata.isNotFound
    } catch (e: Exception) {
        e.rethrowIfCancellation()
        Timber.w(e, "Could not check access to a saved Google Drive folder")
        false
    }

    private companion object {
        const val DRIVE_ROOT_ID = "root"
    }
}
