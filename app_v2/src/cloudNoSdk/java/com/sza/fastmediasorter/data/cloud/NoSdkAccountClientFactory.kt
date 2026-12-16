package com.sza.fastmediasorter.data.cloud

import javax.inject.Inject

/** Inert [CloudAccountClientFactory] of the `cloudNoSdk` source set (FOSS): no SDK, so no per-account client. */
class NoSdkAccountClientFactory @Inject constructor() : CloudAccountClientFactory {

    override fun createDropbox(): DropboxClient? = null

    override fun createGoogleDrive(boundAccount: String): GoogleDriveRestClient? = null

    override fun createOneDrive(boundAccount: String): OneDriveRestClient? = null
}
