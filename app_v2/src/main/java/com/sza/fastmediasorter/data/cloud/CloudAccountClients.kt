package com.sza.fastmediasorter.data.cloud

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of asking [CloudAccountClients] for the client of one account. */
sealed interface CloudAccountClient {

    /** A client bound to the requested account, with a live session. */
    data class Ready(val client: CloudStorageClient) : CloudAccountClient

    /** The account has no usable session; the caller asks the user to sign in to it. */
    data class AuthRequired(val provider: CloudProvider, val accountKey: String?) : CloudAccountClient
}

/**
 * Hands out the cloud client of one (provider, account) pair, so an operation runs in the account of
 * its resource or stops with [CloudAccountClient.AuthRequired] - it never falls back to whichever
 * account happens to be live.
 *
 * A null or blank account key addresses the injected default client, which keeps the behaviour of
 * callers that name no account. Dropbox, Google Drive and OneDrive keep one client instance per
 * account key. Google Drive and OneDrive keys are e-mails, so they are matched case-insensitively.
 */
@Singleton
class CloudAccountClients @Inject constructor(
    private val googleDriveClient: GoogleDriveRestClient,
    private val dropboxClient: DropboxClient,
    private val oneDriveClient: OneDriveRestClient,
    private val factory: CloudAccountClientFactory
) {

    private val dropboxByAccount = ConcurrentHashMap<String, DropboxClient>()
    private val googleByAccount = ConcurrentHashMap<String, GoogleDriveRestClient>()
    private val oneDriveByAccount = ConcurrentHashMap<String, OneDriveRestClient>()

    /** May restore a session from storage, so it belongs on coroutine threads only. */
    suspend fun acquire(provider: CloudProvider, accountKey: String?): CloudAccountClient {
        val key = accountKey?.takeIf { it.isNotBlank() }
        return when {
            key == null -> acquireDefault(provider)
            provider == CloudProvider.DROPBOX -> acquireDropbox(key)
            provider == CloudProvider.GOOGLE_DRIVE -> acquireGoogleDrive(key)
            else -> acquireOneDrive(key)
        }
    }

    /**
     * An already-authenticated client for the account, or null. Never restores and never suspends:
     * it runs on Glide and player threads, where a restore starved the IO pool once.
     */
    fun peek(provider: CloudProvider, accountKey: String?): CloudStorageClient? {
        val key = accountKey?.takeIf { it.isNotBlank() }
        val client: CloudStorageClient? = when {
            key == null -> defaultClient(provider)
            provider == CloudProvider.DROPBOX -> dropboxByAccount[key]
            provider == CloudProvider.GOOGLE_DRIVE -> googleByAccount[emailKey(key)]
            else -> oneDriveByAccount[emailKey(key)]?.takeIf { oneDriveServes(it, key) }
        }
        return client?.takeIf { it.isAuthenticated() }
    }

    /**
     * Forgets the client of one account, so the next [acquire] builds a fresh one. The auth helper
     * calls it after an auth error: the cached session of that instance is the one that just failed.
     */
    fun release(provider: CloudProvider, accountKey: String?) {
        val key = accountKey?.takeIf { it.isNotBlank() } ?: return
        when (provider) {
            CloudProvider.DROPBOX -> dropboxByAccount.remove(key)
            CloudProvider.GOOGLE_DRIVE -> googleByAccount.remove(emailKey(key))
            CloudProvider.ONEDRIVE -> oneDriveByAccount.remove(emailKey(key))
        }
    }

    private fun emailKey(key: String): String = key.lowercase()

    private suspend fun acquireDefault(provider: CloudProvider): CloudAccountClient {
        val client = defaultClient(provider)
        return if (client.isAuthenticated() || restoreDefault(provider)) {
            CloudAccountClient.Ready(client)
        } else {
            CloudAccountClient.AuthRequired(provider, null)
        }
    }

    /** The injected client that follows whichever account of the provider is live; for account-less callers only. */
    fun defaultClient(provider: CloudProvider): CloudStorageClient = when (provider) {
        CloudProvider.GOOGLE_DRIVE -> googleDriveClient
        CloudProvider.DROPBOX -> dropboxClient
        CloudProvider.ONEDRIVE -> oneDriveClient
    }

    private suspend fun restoreDefault(provider: CloudProvider): Boolean = when (provider) {
        CloudProvider.GOOGLE_DRIVE -> googleDriveClient.tryRestoreFromStorage()
        CloudProvider.DROPBOX -> dropboxClient.tryRestoreFromStorage()
        CloudProvider.ONEDRIVE -> oneDriveClient.tryRestoreFromStorage()
    }

    private suspend fun acquireDropbox(key: String): CloudAccountClient {
        val client = dropboxClientFor(key)
        return if (client != null && client.tryRestoreForAccount(key)) {
            CloudAccountClient.Ready(client)
        } else {
            client?.let { dropboxByAccount.remove(key, it) }
            CloudAccountClient.AuthRequired(CloudProvider.DROPBOX, key)
        }
    }

    private fun dropboxClientFor(key: String): DropboxClient? =
        dropboxByAccount[key] ?: factory.createDropbox()?.let { created ->
            dropboxByAccount.putIfAbsent(key, created) ?: created
        }

    private suspend fun acquireGoogleDrive(key: String): CloudAccountClient {
        val client = googleClientFor(key)
        return if (client != null && client.tryRestoreForAccount(key)) {
            CloudAccountClient.Ready(client)
        } else {
            client?.let { googleByAccount.remove(emailKey(key), it) }
            CloudAccountClient.AuthRequired(CloudProvider.GOOGLE_DRIVE, key)
        }
    }

    private suspend fun acquireOneDrive(key: String): CloudAccountClient {
        val client = oneDriveClientFor(key)
        return if (client != null && client.tryRestoreForAccount(key) && oneDriveServes(client, key)) {
            CloudAccountClient.Ready(client)
        } else {
            client?.let { oneDriveByAccount.remove(emailKey(key), it) }
            CloudAccountClient.AuthRequired(CloudProvider.ONEDRIVE, key)
        }
    }

    private fun oneDriveServes(client: OneDriveRestClient, key: String): Boolean =
        client.getAccountEmail().equals(key, ignoreCase = true)

    private fun oneDriveClientFor(key: String): OneDriveRestClient? =
        oneDriveByAccount[emailKey(key)] ?: factory.createOneDrive(key)?.let { created ->
            oneDriveByAccount.putIfAbsent(emailKey(key), created) ?: created
        }

    private fun googleClientFor(key: String): GoogleDriveRestClient? =
        googleByAccount[emailKey(key)] ?: factory.createGoogleDrive(key)?.let { created ->
            googleByAccount.putIfAbsent(emailKey(key), created) ?: created
        }
}
