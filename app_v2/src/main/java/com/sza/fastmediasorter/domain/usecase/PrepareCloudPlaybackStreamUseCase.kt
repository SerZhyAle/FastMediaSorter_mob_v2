package com.sza.fastmediasorter.domain.usecase

import androidx.media3.datasource.DataSource
import com.sza.fastmediasorter.data.cloud.CloudAccountClient
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudLocations
import com.sza.fastmediasorter.data.cloud.datasource.CloudDataSourceFactory
import com.sza.fastmediasorter.data.cloud.datasource.asResolver
import javax.inject.Inject

/**
 * Acquires the account bound to a `cloud://` playback path and builds the [DataSource.Factory]
 * so ExoPlayer opens the stream with an already-authenticated client.
 */
class PrepareCloudPlaybackStreamUseCase @Inject constructor(
    private val accountClients: CloudAccountClients
) {

    /** Result of preparing the cloud stream [DataSource.Factory] for playback. */
    sealed interface CloudPlaybackStreamResult {

        /** Stream factory ready for ExoPlayer setup. */
        data class Ready(val dataSourceFactory: DataSource.Factory) : CloudPlaybackStreamResult

        /** The target account has no active session; UI should surface sign-in prompt for [providerDisplayName]. */
        data class AuthRequired(val providerDisplayName: String) : CloudPlaybackStreamResult
    }

    fun hasNamedAccount(path: String): Boolean = CloudLocations.accountOf(path) != null

    suspend operator fun invoke(path: String): CloudPlaybackStreamResult {
        val location = CloudLocations.parse(path)
        val accountKey = location?.accountKey
        if (location != null && accountKey != null &&
            accountClients.acquire(location.provider, accountKey) !is CloudAccountClient.Ready
        ) {
            val providerName = location.provider.name.lowercase().replaceFirstChar { it.uppercase() }
            return CloudPlaybackStreamResult.AuthRequired(providerName)
        }
        return CloudPlaybackStreamResult.Ready(CloudDataSourceFactory(accountClients.asResolver()))
    }
}
