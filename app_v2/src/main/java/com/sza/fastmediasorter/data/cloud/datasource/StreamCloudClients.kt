package com.sza.fastmediasorter.data.cloud.datasource

import androidx.media3.datasource.DataSource
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import javax.inject.Inject
import javax.inject.Singleton

/** Builds the `cloud://` [DataSource.Factory] the background audio service streams from. */
@Singleton
class StreamCloudClients @Inject constructor(
    private val accountClients: CloudAccountClients,
) {
    fun dataSourceFactory(): DataSource.Factory = CloudDataSourceFactory(accountClients.asResolver())
}
