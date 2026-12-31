package com.sza.fastmediasorter.data.remote.sftp.server

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.network.LanAddressResolver
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpDriveRendezvousPublisher
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.data.repository.settings.ExchangeGrantRepository
import com.sza.fastmediasorter.data.repository.settings.SftpServerSettingsStore
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpServerAuthMode
import com.sza.fastmediasorter.domain.model.SftpServerConfig
import com.sza.fastmediasorter.domain.model.SftpServerFailure
import com.sza.fastmediasorter.domain.model.SftpServerPauseReason
import com.sza.fastmediasorter.domain.model.SftpServerState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.util.OsUtils
import org.apache.sshd.common.util.io.PathUtils
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import timber.log.Timber
import java.io.IOException
import java.net.BindException
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the embedded SFTP server: builds a MINA [SshServer] on start, tears it down on stop, and
 * publishes what it is doing as [state].
 *
 * Nothing heavy is built at injection time - the server object, its thread pools and the listening
 * socket exist only between [start] and [stop], per the rule that protocol clients are never built
 * eagerly in a global scope (`docs/ARCHITECTURE.md`).
 *
 * The listener binds `0.0.0.0`: the same socket answers on Wi-Fi, Ethernet and any VPN or tunnel the
 * user set up. With an exchange server configured, [SftpServerTunnelManager] also registers outward and
 * splices relayed tunnels to this listener (contract ANYWHERE-ACCESS); without one the server builds no
 * transport of its own. [SftpDriveRendezvousPublisher] keeps the current LAN endpoints published in the
 * user's private Drive space, so a paired device finds a changed address (contract DEVICE-EXCHANGE
 * section 8). Only the SFTP subsystem is installed, so a client gets no shell.
 */
// The server's collaborators are all distinct stores and transports it owns the lifecycle of; grouping them
// into a holder would only hide the same dependencies one level down.
@Suppress("LongParameterList")
@Singleton
class SftpServerController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsStore: SftpServerSettingsStore,
    private val identityStore: SftpServerIdentityStore,
    private val capabilityAvailability: CapabilityAvailability,
    private val mediaCapabilities: MediaCapabilities,
    private val tunnelManager: SftpServerTunnelManager,
    private val rendezvousPublisher: SftpDriveRendezvousPublisher,
    private val grantStore: ExchangeGrantRepository,
    private val offeredStorageManager: OfferedStorageManager,
    private val accountStore: DeviceExchangeAccountStore,
    private val circleStore: DeviceExchangeCircleStore,
    @ApplicationScope private val appScope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    private val mutableState = MutableStateFlow<SftpServerState>(SftpServerState.Stopped)
    val state: StateFlow<SftpServerState> = mutableState.asStateFlow()

    private val mutex = Mutex()
    private var server: SshServer? = null
    private var rootsJob: Job? = null
    private var volumeWatcher: StorageVolumeChangeWatcher? = null

    /** One served folder: the tree URI or canonical path a grant names and the node the file system serves. */
    private class ServedRoot(val treeUri: String, val node: SftpServerNode)

    @Volatile
    private var roots: List<ServedRoot> = emptyList()

    @Volatile
    private var readOnlyRules: List<SftpPathConfinement.ReadOnlyRule> = emptyList()

    private val pathConfinement: SftpPathConfinement by lazy { SftpPathConfinement.forContext(context) }

    private val grantLogins = SftpGrantLogins()

    fun isAvailable(): Boolean = capabilityAvailability.isSftpServerAvailable(mediaCapabilities)

    /** Starts the server unless it runs already; returns the resulting state. */
    suspend fun start(): SftpServerState = mutex.withLock {
        val current = mutableState.value
        if (current is SftpServerState.Running) return@withLock current
        val result = if (!PermissionHelper.hasLocalNetworkPermission(context)) {
            // Inbound TCP from the LAN needs the grant at targetSdk 37; without it the server would
            // report Running while every client connection is dropped by the platform.
            SftpServerState.Failed(SftpServerFailure.LOCAL_NETWORK_DENIED)
        } else if (isAvailable() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mutableState.value = SftpServerState.Starting
            startLocked()
        } else {
            SftpServerState.Failed(SftpServerFailure.UNAVAILABLE)
        }
        mutableState.value = result
        result
    }

    /**
     * Stops the server; safe to call when nothing runs. Completes on the application scope. A [pauseReason]
     * ends it as [SftpServerState.Paused] and tells the Drive record why (DEVICE-EXCHANGE 26 item DC).
     */
    fun stop(pauseReason: SftpServerPauseReason? = null) {
        // UNDISPATCHED enters the FIFO mutex queue on the calling thread, so a start() called right
        // after this stop() runs after it instead of racing a stop still waiting to be dispatched.
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            mutex.withLock { stopLocked(pauseReason) }
        }
    }

    /**
     * The person's own "off": the one stop that clears the stored start intent, so the next foreground does not
     * bring the share back (S4225).
     */
    fun stopByUser() {
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            mutex.withLock {
                settingsStore.setEnabled(false)
                stopLocked(null)
                mutableState.value = SftpServerState.Stopped
            }
        }
    }

    /**
     * Advertises the LAN addresses as they are now, while the server runs: the state the notification and the
     * settings show, and, when the list changed, the tunnel registration and the Drive record. The listener is
     * bound to every interface, so nothing re-binds.
     */
    fun refreshAddresses() {
        appScope.launch(ioDispatcher) {
            mutex.withLock {
                val running = mutableState.value as? SftpServerState.Running ?: return@withLock
                val current = advertisedAddresses()
                if (current == running.addresses) return@withLock
                mutableState.value = running.copy(addresses = current)
                restartTunnel()
            }
        }
    }

    /**
     * Re-registers on the exchange server with the settings as they are now; a stopped server has no
     * registration to renew. A registration whose settings were switched off ends here as well.
     */
    fun restartTunnel() {
        val running = mutableState.value as? SftpServerState.Running ?: return
        tunnelManager.start(running.port, advertisedAddresses())
        rendezvousPublisher.start(running.port, ::advertisedAddresses)
    }

    /** The LAN addresses a client can use right now; never a loopback address. */
    fun advertisedAddresses(): List<String> = listOfNotNull(LanAddressResolver(context).resolve())

    /**
     * Re-reads the grants (contract DEVICE-EXCHANGE items BD and BE) so a new grant logs in at once and a withdrawn
     * one is refused at its next attempt. A grant whose password the secret store no longer decrypts stays out.
     */
    suspend fun refreshGrantLogins() {
        val live = grantStore.snapshot().mapNotNull { grant ->
            grantStore.password(grant.login)?.let { SftpGrantLogins.Live(grant, it) }
        }
        grantLogins.replace(live)
    }

    /** Ends every open session of [login]: a withdrawn grant must not keep the sessions it opened (item BD). */
    fun closeSessionsOf(login: String) {
        server?.activeSessions?.filter { it.username == login }?.forEach { it.close(true) }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun startLocked(): SftpServerState {
        val snapshot = settingsStore.snapshot()
        val personalMode = isPersonalModeActive()
        if (personalMode) {
            offeredStorageManager.seedPreLinkSharesIfNeeded()
        }
        val activeRoots = withContext(ioDispatcher) { resolveActiveRoots(snapshot.rootUris, personalMode) }
        roots = activeRoots.first
        readOnlyRules = activeRoots.second
        refreshGrantLogins()
        // The server launches with the configuration readiness was judged on; only the password is
        // taken from the credential read, which may have just generated it.
        val config = when (snapshot.authMode) {
            SftpServerAuthMode.PASSWORD -> snapshot.copy(password = identityStore.clientCredentials().password)
            SftpServerAuthMode.PUBLIC_KEY -> snapshot
        }
        val credentialsReady = when (config.authMode) {
            SftpServerAuthMode.PASSWORD -> config.password != null
            SftpServerAuthMode.PUBLIC_KEY -> parseAuthorizedKeys(config.authorizedKeys).isNotEmpty()
        }
        return when {
            roots.isEmpty() -> SftpServerState.Failed(SftpServerFailure.NO_SHARED_FOLDERS)
            !credentialsReady -> SftpServerState.Failed(SftpServerFailure.NO_CREDENTIAL)
            else -> launchServer(config, identityStore.hostKeyPair())
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun launchServer(config: SftpServerConfig, hostKey: KeyPair): SftpServerState =
        withContext(ioDispatcher) {
            try {
                val instance = buildServer(config, hostKey)
                startOrRelease(instance)
                server = instance
                watchRoots()
                tunnelManager.start(instance.port, advertisedAddresses())
                rendezvousPublisher.start(instance.port, ::advertisedAddresses)
                Timber.i("SftpServerController: listening on port %d", instance.port)
                SftpServerState.Running(instance.port, advertisedAddresses())
            } catch (e: BindException) {
                Timber.w(e, "SftpServerController: port %d is taken", config.port)
                SftpServerState.Failed(SftpServerFailure.PORT_IN_USE)
            } catch (e: IOException) {
                Timber.e(e, "SftpServerController: server failed to start")
                SftpServerState.Failed(SftpServerFailure.START_FAILED)
            }
        }

    /** A server whose start threw is never stored in [server], so nothing else would stop its thread pools. */
    private fun startOrRelease(instance: SshServer) {
        try {
            instance.start()
        } catch (e: IOException) {
            try {
                instance.stop(true)
            } catch (stopFailure: IOException) {
                e.addSuppressed(stopFailure)
            }
            throw e
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildServer(config: SftpServerConfig, hostKey: KeyPair): SshServer {
        OsUtils.setAndroid(true)
        // Android has no "user.home": without a resolver ServerBuilder's static init throws while locating the
        // default authorized_keys file, and the class stays unusable for the rest of the process.
        PathUtils.setUserHomeFolderResolver { context.filesDir.toPath() }
        return SshServer.setUpDefaultServer().apply {
            host = BIND_ALL_INTERFACES
            port = config.port
            keyPairProvider = KeyPairProvider.wrap(hostKey)
            fileSystemFactory = SftpSafFileSystemFactory(
                confinement = pathConfinement,
                readOnlyRulesSupplier = { readOnlyRules },
            ) { user ->
                grantLogins.rootsFor(user, config.username, roots) { it.treeUri }.map { it.node }
            }
            subsystemFactories = listOf(
                SftpSubsystemFactory.Builder().withFileSystemAccessor(SftpSafFileSystemAccessor).build(),
            )
            when (config.authMode) {
                SftpServerAuthMode.PASSWORD -> {
                    passwordAuthenticator = passwordAuthenticator(config)
                    publickeyAuthenticator = null
                }
                SftpServerAuthMode.PUBLIC_KEY -> {
                    // A grant login always logs in by its password, whatever the install's own login uses.
                    passwordAuthenticator = PasswordAuthenticator { user, password, _ ->
                        grantLogins.accepts(user, password)
                    }
                    keyboardInteractiveAuthenticator = null
                    publickeyAuthenticator = publicKeyAuthenticator(config)
                }
            }
        }
    }

    private fun passwordAuthenticator(config: SftpServerConfig): PasswordAuthenticator {
        val expected = config.password.orEmpty().toByteArray(Charsets.UTF_8)
        return PasswordAuthenticator { user, password, _ ->
            // Constant-time: the comparison must not tell a LAN attacker how many characters matched.
            val install = user == config.username && expected.isNotEmpty() &&
                MessageDigest.isEqual(expected, password.orEmpty().toByteArray(Charsets.UTF_8))
            install || grantLogins.accepts(user, password)
        }
    }

    private fun publicKeyAuthenticator(config: SftpServerConfig): PublickeyAuthenticator {
        val delegate = PublickeyAuthenticator.fromAuthorizedEntries(
            AUTHORIZED_KEYS_SOURCE,
            null,
            parseAuthorizedKeys(config.authorizedKeys),
            PublicKeyEntryResolver.IGNORING,
        )
        return PublickeyAuthenticator { user, key, session ->
            user == config.username && delegate.authenticate(user, key, session)
        }
    }

    /** A line MINA cannot parse, or whose key type it cannot decode here, is dropped rather than fatal. */
    private fun parseAuthorizedKeys(lines: List<String>): List<AuthorizedKeyEntry> = lines.mapNotNull { line ->
        try {
            AuthorizedKeyEntry.parseAuthorizedKeyEntry(line)
                ?.takeIf { it.resolvePublicKey(null, PublicKeyEntryResolver.IGNORING) != null }
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "SftpServerController: unparsable authorized key skipped")
            null
        } catch (e: GeneralSecurityException) {
            Timber.w(e, "SftpServerController: unsupported authorized key skipped")
            null
        }
    }

    /**
     * Keeps served roots in step with strict-mode settings, P10a offered entries, removable storage
     * attach/detach events, and circle mode/epoch changes.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun watchRoots() {
        rootsJob?.cancel()
        volumeWatcher?.stop()
        volumeWatcher = StorageVolumeChangeWatcher(context) {
            offeredStorageManager.notifyStoragesChanged()
        }.also(StorageVolumeChangeWatcher::start)
        rootsJob = appScope.launch(ioDispatcher) {
            var initial = true
            val triggers = merge(
                settingsStore.values.map { config: SftpServerConfig -> config.rootUris }.distinctUntilChanged()
                    .map { Unit },
                offeredStorageManager.changes.drop(1).map { Unit },
                circleStore.stateChanges.map { Unit },
            )
            triggers.collect {
                val personalMode = isPersonalModeActive()
                if (personalMode) {
                    offeredStorageManager.seedPreLinkSharesIfNeeded()
                }
                val uris = settingsStore.snapshot().rootUris
                val (resolved, rules) = resolveActiveRoots(uris, personalMode)
                // Under the mutex: a resolve still running when stopLocked cleared the roots
                // must not bring them back for a server that no longer runs.
                mutex.withLock {
                    if (server != null) {
                        roots = resolved
                        readOnlyRules = rules
                        if (!initial) {
                            tunnelManager.requestReseal()
                            restartTunnel()
                        }
                    }
                }
                initial = false
            }
        }
    }

    private suspend fun stopLocked(pauseReason: SftpServerPauseReason?) {
        val offlineReason = pauseReason?.let { SftpRendezvousDevice.OFFLINE_REASON_TIME_LIMIT }
        tunnelManager.stop(offlineReason)
        rendezvousPublisher.stop(offlineReason)
        volumeWatcher?.stop()
        volumeWatcher = null
        rootsJob?.cancel()
        rootsJob = null
        val running = server
        server = null
        roots = emptyList()
        readOnlyRules = emptyList()
        if (running != null) {
            withContext(ioDispatcher) {
                try {
                    running.stop(true)
                } catch (e: IOException) {
                    Timber.w(e, "SftpServerController: server did not stop cleanly")
                }
            }
        }
        // The service stops itself after a failed start, and its onDestroy stops again after a pause; neither
        // stop may wipe the reason the settings surface is about to show.
        val current = mutableState.value
        mutableState.value = when {
            pauseReason != null -> SftpServerState.Paused(pauseReason)
            running == null && (current is SftpServerState.Failed || current is SftpServerState.Paused) -> current
            else -> SftpServerState.Stopped
        }
    }

    private suspend fun isPersonalModeActive(): Boolean {
        val outgoing = accountStore.outgoing()?.takeIf { it.mayProduce }
        if (outgoing != null) {
            val state = circleStore.state(outgoing.deviceId)
            if (state.mode == CircleMode.PERSONAL && state.identity != null) return true
        }
        return accountStore.snapshot().any { entry ->
            entry.mayProduce && circleStore.state(entry.deviceId).let {
                it.mode == CircleMode.PERSONAL && it.identity != null
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun resolveActiveRoots(
        strictUris: List<String>,
        personalMode: Boolean,
    ): Pair<List<ServedRoot>, List<SftpPathConfinement.ReadOnlyRule>> {
        if (!personalMode) {
            return resolveRoots(strictUris) to emptyList()
        }
        val entries = offeredStorageManager.entries
        val resolved = SftpServedRoots.resolveOffered(context, entries, pathConfinement)
            .map { ServedRoot(it.key, it.node) }
        return resolved to offeredStorageManager.readOnlyRules()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun resolveRoots(uris: List<String>): List<ServedRoot> =
        SftpServedRoots.resolve(context, uris).map { (uri, node) -> ServedRoot(uri, node) }

    private companion object {
        const val BIND_ALL_INTERFACES = "0.0.0.0"
        const val AUTHORIZED_KEYS_SOURCE = "fms-sftp-server-settings"
    }
}
