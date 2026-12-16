package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.cloud.CloudAccountClient
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.CloudStorageClient
import com.sza.fastmediasorter.domain.model.MediaResource
import timber.log.Timber
import javax.inject.Inject

/**
 * Verifies that the cloud account bound to a [MediaResource] has a usable session before scanning,
 * including the Google Drive listing probe for restored tokens refused by the API.
 */
class VerifyCloudAccountAuthUseCase @Inject constructor(
    private val accountClients: CloudAccountClients
) {

    suspend operator fun invoke(resource: MediaResource, provider: CloudProvider): Boolean {
        return when (val acquired = accountClients.acquire(provider, resource.credentialsId)) {
            is CloudAccountClient.Ready -> probeAllows(acquired.client, resource, provider)
            is CloudAccountClient.AuthRequired -> {
                Timber.w("VerifyCloudAccountAuthUseCase: $provider account has no session")
                false
            }
        }
    }

    /** Google Drive keeps the listing probe: a restored session can still be refused by the API. */
    private suspend fun probeAllows(
        client: CloudStorageClient,
        resource: MediaResource,
        provider: CloudProvider
    ): Boolean {
        if (provider != CloudProvider.GOOGLE_DRIVE) return true
        val probe = client.listFiles(resource.cloudFolderId ?: "root")
        return !(probe is CloudResult.Error && isAuthError(probe.message))
    }

    private fun isAuthError(message: String) =
        message.contains("401", ignoreCase = true) ||
            message.contains("unauthorized", ignoreCase = true) ||
            message.contains("authentication", ignoreCase = true) ||
            message.contains("not authenticated", ignoreCase = true)
}
