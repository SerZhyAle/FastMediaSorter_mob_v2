package com.sza.fastmediasorter.data.cloud

import android.content.Context
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.network.NetworkReachabilityGate
import com.sza.fastmediasorter.data.cloud.helpers.DropboxCredentialsManager
import com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveCredentialsManager
import com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveHttpClient
import com.sza.fastmediasorter.data.local.db.PendingRevocationDao
import com.sza.fastmediasorter.data.network.lifecycle.NetworkLifecycleBootstrapper
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import javax.inject.Inject

/**
 * SDK-backed [CloudAccountClientFactory] of the `cloudSdk` source set.
 *
 * Builds the provider clients by hand from the dependencies Hilt would give them, so each call yields
 * a new instance regardless of the `@Singleton` annotation on the class: a session lives in the
 * instance, and one instance per account is what keeps two accounts from sharing it.
 */
@Suppress("LongParameterList")
class CloudSdkAccountClientFactory @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val networkCredentialsRepository: NetworkCredentialsRepository,
    private val reachabilityGate: NetworkReachabilityGate,
    private val lifecycleBootstrapper: dagger.Lazy<NetworkLifecycleBootstrapper>,
    private val dropboxCredentialsManager: DropboxCredentialsManager,
    private val googleCredentialsManager: GoogleDriveCredentialsManager,
    private val googleHttpClient: GoogleDriveHttpClient,
    private val pendingRevocationDao: PendingRevocationDao,
    private val identityRepository: GoogleIdentityRepository,
    private val googleDriveScopePolicy: GoogleDriveScopePolicy,
    @ApplicationScope private val applicationScope: CoroutineScope,
    private val oneDriveMsalAppProvider: OneDriveMsalAppProvider
) : CloudAccountClientFactory {

    override fun createDropbox(): DropboxClient = DropboxClientImpl(
        context,
        networkCredentialsRepository,
        reachabilityGate,
        lifecycleBootstrapper,
        dropboxCredentialsManager
    )

    override fun createGoogleDrive(boundAccount: String): GoogleDriveRestClient = GoogleDriveRestClient(
        context,
        googleCredentialsManager,
        googleHttpClient,
        pendingRevocationDao,
        networkCredentialsRepository,
        reachabilityGate,
        lifecycleBootstrapper,
        identityRepository,
        // Its own holder: the shared one keeps a single active credential, which a second account would swap.
        GoogleDriveBrowserAuthManagerImpl(
            context,
            googleCredentialsManager,
            networkCredentialsRepository,
            googleDriveScopePolicy
        ),
        googleDriveScopePolicy,
        boundAccount
    )

    override fun createOneDrive(boundAccount: String): OneDriveRestClient = OneDriveRestClientImpl(
        context,
        pendingRevocationDao,
        networkCredentialsRepository,
        applicationScope,
        reachabilityGate,
        lifecycleBootstrapper,
        oneDriveMsalAppProvider,
        boundAccount
    )
}
