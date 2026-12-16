package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.domain.cloud.CloudCachedAccountSource
import javax.inject.Inject
import javax.inject.Singleton

/** Reads cached SDK accounts for providers whose token store holds accounts outside Room credentials. */
@Singleton
class CloudCachedAccountSourceImpl @Inject constructor(
    private val oneDriveClient: dagger.Lazy<OneDriveRestClient>
) : CloudCachedAccountSource {

    override suspend fun listCachedAccountEmails(providerName: String): List<String> =
        if (providerName == CloudProvider.ONEDRIVE.name) {
            oneDriveClient.get().listCachedAccounts()
        } else {
            emptyList()
        }
}
