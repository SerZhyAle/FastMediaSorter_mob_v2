package com.sza.fastmediasorter.data.remote.sftp.anywhere

import android.os.Build
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.cloud.GoogleDriveSftpRendezvousDataSource
import com.sza.fastmediasorter.data.remote.sftp.server.SftpServerIdentityStore
import com.sza.fastmediasorter.data.repository.settings.SftpRendezvousIdentityStore
import com.sza.fastmediasorter.data.repository.settings.SftpServerSettingsStore
import com.sza.fastmediasorter.domain.model.SftpPairingPayload
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousRequest
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.isFreshAt
import com.sza.fastmediasorter.utils.SshFingerprintNormalizer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The producer side of the Drive channel of contract DEVICE-EXCHANGE section 8: while the embedded SFTP
 * server runs, this device's record says `online` and the share's resource record carries its current
 * direct endpoints, rewritten when the addresses change, when the announce interval elapses and when a
 * consumer asks. On stop the device record turns `offline` and the resource record stays, because a stopped
 * share is listed as offline, not as gone (section 9 rule 3).
 *
 * The record carries `access` - the endpoints and the password - only while the user has opted in to it
 * (section 15 item X); otherwise it lists the share without them, and a change of the opt-in rewrites it at
 * the next poll, so turning it off takes the password back off Drive.
 *
 * Rendezvous only - nothing is relayed through Drive. With no `drive.appdata` token the store answers
 * every call with a failure and the loop just retries at the announce interval, so a device without a
 * Google account pays one silent token lookup per interval and nothing else.
 */
@Singleton
@Suppress("LongParameterList")
class SftpDriveRendezvousPublisher @Inject constructor(
    private val store: GoogleDriveSftpRendezvousDataSource,
    private val identityStore: SftpServerIdentityStore,
    private val settings: SftpServerSettingsStore,
    private val ids: SftpRendezvousIdentityStore,
    private val composer: DriveDeviceRecordComposer,
    private val shareNameResolver: SftpShareNameResolver,
    @ApplicationScope private val appScope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    private var job: Job? = null

    // Every start and stop opens a generation; a presence write of an older one is dropped under [presenceWrites],
    // so a stop's offline record can never land after the online record of the restart that followed it.
    private var generation = 0L
    private val presenceWrites = Mutex()

    /** Starts (or restarts) publishing a server on [port] reachable on whatever [addresses] returns at each tick. */
    @Synchronized
    fun start(port: Int, addresses: () -> List<String>) {
        job?.cancel()
        val started = ++generation
        job = appScope.launch(ioDispatcher) { run(started, port, addresses) }
    }

    /**
     * Stops publishing and marks this device offline, unless a restart claimed the channel meanwhile.
     * [offlineReason] rides the offline record only (DEVICE-EXCHANGE 26 item DC).
     */
    @Synchronized
    fun stop(offlineReason: String? = null) {
        val running = job ?: return
        job = null
        running.cancel()
        val stopped = ++generation
        appScope.launch(ioDispatcher) {
            running.join()
            writeDevice(
                stopped,
                ids.deviceId(),
                SftpRendezvousDevice.PRESENCE_OFFLINE,
                System.currentTimeMillis(),
                offlineReason,
            )
        }
    }

    @Synchronized
    private fun isCurrent(owner: Long): Boolean = generation == owner

    private suspend fun run(owner: Long, port: Int, addresses: () -> List<String>) {
        val fingerprint = SshFingerprintNormalizer.canonical(identityStore.hostKeyFingerprint()) ?: return
        val deviceId = ids.deviceId()
        val binding = ids.resourceIdFor(fingerprint)
        cleanUp(deviceId, binding.retiredResourceId)
        val handled = HashSet<String>()
        var lastAttemptMs: Long? = null
        var published: Publication? = null
        while (currentCoroutineContext().isActive) {
            val now = System.currentTimeMillis()
            val shared = settings.driveAccessShared.first()
            val name = shareNameResolver.resolve()
            val current = Publication(shared, if (shared) addresses() else emptyList(), name)
            val due = lastAttemptMs == null || now - lastAttemptMs >= ANNOUNCE_INTERVAL_MS
            val changed = published != null && current != published
            val asked = published != null && wasAsked(deviceId, handled)
            if (due || changed || asked) {
                published = current.takeIf {
                    announce(owner, deviceId, binding.resourceId, fingerprint, port, it, now)
                }
                lastAttemptMs = now
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun announce(
        owner: Long,
        deviceId: String,
        resourceId: String,
        fingerprint: String,
        port: Int,
        publication: Publication,
        now: Long,
    ): Boolean {
        val deviceWritten = writeDevice(owner, deviceId, SftpRendezvousDevice.PRESENCE_ONLINE, now)
        // A shared phone with no LAN address has nothing a consumer could dial; its device record alone says it
        // is up. An unshared record carries no address anyway, so it is written regardless.
        if (!deviceWritten || (publication.shared && publication.hosts.isEmpty())) return deviceWritten
        val descriptor = if (publication.shared) descriptor(port, publication.hosts) else null
        val resource = SftpRendezvousResource(
            resourceId = resourceId,
            deviceId = deviceId,
            kind = SftpRendezvousResource.KIND_SFTP_SHARE,
            name = publication.name,
            descriptor = descriptor,
            updatedAtMs = now,
            writtenAtMs = now,
            ttlSeconds = RECORD_TTL_SECONDS,
            hostKeyFingerprint = fingerprint,
            identityRoot = WHOLE_SERVER_ROOT,
        )
        return store.writeResource(resource)
            .onSuccess { Timber.i("SftpDriveRendezvousPublisher: published %d endpoint(s)", publication.hosts.size) }
            .onFailure { Timber.i("SftpDriveRendezvousPublisher: resource record skipped (%s)", it.message) }
            .isSuccess
    }

    private suspend fun descriptor(port: Int, hosts: List<String>): String {
        val credentials = identityStore.clientCredentials()
        return SftpPairingPayload(
            hosts = hosts,
            port = port,
            username = credentials.username,
            password = credentials.password,
            hostKeyFingerprint = credentials.hostKeyFingerprint,
        ).encode()
    }

    private suspend fun writeDevice(
        owner: Long,
        deviceId: String,
        presence: String,
        now: Long,
        offlineReason: String? = null,
    ): Boolean {
        // The composer owns the key and the command capabilities (1.30 item HI); this writer owns presence, roles
        // and the offline reason, so a share started or stopped never changes what the record declares.
        val device = composer.compose(
            SftpRendezvousDevice(
                deviceId = deviceId,
                deviceName = Build.MODEL.orEmpty(),
                product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
                productVersion = BuildConfig.VERSION_NAME,
                platform = SftpRendezvousDevice.PLATFORM_ANDROID,
                roles = listOf(
                    SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER,
                    SftpRendezvousDevice.ROLE_RESOURCE_CONSUMER
                ),
                presence = presence,
                updatedAtMs = now,
                writtenAtMs = now,
                ttlSeconds = RECORD_TTL_SECONDS,
                offlineReason = offlineReason,
            )
        )
        return presenceWrites.withLock {
            if (!isCurrent(owner)) {
                Timber.d("SftpDriveRendezvousPublisher: %s record of a superseded start/stop dropped", presence)
                return@withLock false
            }
            store.writeDevice(device)
                .onFailure { Timber.i("SftpDriveRendezvousPublisher: %s record skipped (%s)", presence, it.message) }
                .isSuccess
        }
    }

    /**
     * A device deletes only its own files (section 8.1): the record of a share it replaced, and the expired
     * requests it wrote as a consumer.
     */
    private suspend fun cleanUp(deviceId: String, retiredResourceId: String?) {
        retiredResourceId?.let { retired ->
            store.deleteResource(retired)
                .onFailure { Timber.i("SftpDriveRendezvousPublisher: retired resource kept (%s)", it.message) }
        }
        val requests = store.snapshot(requestsOnly = true).getOrNull()?.requests ?: return
        val now = System.currentTimeMillis()
        requests.filter { it.record.fromDeviceId == deviceId && !it.record.isFreshAt(now, it.modifiedMs) }
            .forEach { entry -> store.delete(entry.fileId) }
    }

    /** A request is deleted by its writer, so a handled one is only remembered, never deleted here. */
    private suspend fun wasAsked(deviceId: String, handled: MutableSet<String>): Boolean {
        val requests = store.snapshot(requestsOnly = true).getOrNull()?.requests ?: return false
        val now = System.currentTimeMillis()
        val fresh = requests.filter { entry ->
            entry.name !in handled && entry.record.toDeviceId == deviceId &&
                entry.record.action == SftpRendezvousRequest.ACTION_ANNOUNCE &&
                entry.record.isFreshAt(now, entry.modifiedMs)
        }
        handled.retainAll(requests.map { it.name }.toSet())
        handled.addAll(fresh.map { it.name })
        return fresh.isNotEmpty()
    }

    /** What the last successful announce put on Drive: whether `access` went with it, its endpoints and its name. */
    private data class Publication(val shared: Boolean, val hosts: List<String>, val name: String)

    companion object {
        // The published resource is the whole server: every served folder sits under its root (item BA).
        private const val WHOLE_SERVER_ROOT = "/"

        // Start values; the rung 3 device test measures battery against discovery delay before they freeze.
        // The announce interval stays at most a third of the TTL, as amendment 0.12 C of the contract asks.
        const val POLL_INTERVAL_MS = 2 * 60 * 1_000L
        const val ANNOUNCE_INTERVAL_MS = 10 * 60 * 1_000L
        const val RECORD_TTL_SECONDS = 30 * 60L
    }
}
