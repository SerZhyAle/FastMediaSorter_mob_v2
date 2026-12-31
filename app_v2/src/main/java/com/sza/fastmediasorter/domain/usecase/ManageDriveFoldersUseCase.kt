package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.cloud.AuthResult
import com.sza.fastmediasorter.data.cloud.CloudAccountClient
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudFile
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.CloudStorageClient
import com.sza.fastmediasorter.domain.model.DriveFolder
import com.sza.fastmediasorter.domain.model.DriveFoldersResult
import timber.log.Timber
import javax.inject.Inject

/**
 * Lists and creates Google Drive folders in exactly the account asked for.
 *
 * Another live account never answers instead: its folders would be saved under the requested account and
 * read as missing later. Only a caller that names no account gets the default client.
 */
class ManageDriveFoldersUseCase @Inject constructor(
    private val accountClients: CloudAccountClients,
    private val networkStateMonitor: NetworkStateMonitor
) {

    /** Subfolders of [parentId], or of the top level of My Drive when it is null. */
    suspend fun list(accountEmail: String?, parentId: String?): DriveFoldersResult<List<DriveFolder>> =
        request(
            accountEmail,
            call = { client -> client.listFolders(parentId) },
            toDomain = { folders -> folders.map { it.toDriveFolder() } }
        )

    suspend fun create(accountEmail: String?, name: String, parentId: String?): DriveFoldersResult<DriveFolder> =
        request(
            accountEmail,
            call = { client -> client.createFolder(name, parentId) },
            toDomain = { it.toDriveFolder() }
        )

    private suspend fun <T, R> request(
        accountEmail: String?,
        call: suspend (CloudStorageClient) -> CloudResult<T>,
        toDomain: (T) -> R
    ): DriveFoldersResult<R> {
        val client = signedInClient(accountEmail) ?: return offlineOr(DriveFoldersResult.SignInRequired)
        return when (val result = call(client)) {
            is CloudResult.Success -> DriveFoldersResult.Success(toDomain(result.data))
            is CloudResult.Error -> {
                Timber.e("Google Drive folder request failed: ${result.message}")
                offlineOr(DriveFoldersResult.Failed)
            }
        }
    }

    // Judged after the failure: a token cached earlier may still authenticate with the network off.
    private fun <R> offlineOr(failure: DriveFoldersResult<R>): DriveFoldersResult<R> =
        if (networkStateMonitor.isInternetAvailable()) failure else DriveFoldersResult.Offline

    private suspend fun signedInClient(accountEmail: String?): CloudStorageClient? {
        val client = if (accountEmail.isNullOrBlank()) {
            accountClients.defaultClient(CloudProvider.GOOGLE_DRIVE)
        } else {
            (accountClients.acquire(CloudProvider.GOOGLE_DRIVE, accountEmail) as? CloudAccountClient.Ready)?.client
        }
        // Minting the token first makes a dead session read as "sign in" and not as a failed listing.
        val authError = client?.authenticate() as? AuthResult.Error
        if (client == null || authError != null) {
            Timber.e("Google Drive authentication failed: ${authError?.message ?: "the account has no session"}")
        }
        return client.takeIf { authError == null }
    }

    private fun CloudFile.toDriveFolder() = DriveFolder(id = id, name = name, mimeType = mimeType)
}
