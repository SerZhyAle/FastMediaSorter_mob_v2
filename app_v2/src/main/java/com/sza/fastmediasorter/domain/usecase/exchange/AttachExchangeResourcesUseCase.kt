package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.broadcast.BroadcastMode
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePeerStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePinStore
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.ExchangeDirectoryRepository
import com.sza.fastmediasorter.domain.model.AttachmentPin
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.ExchangeAttachPlanner
import com.sza.fastmediasorter.domain.model.ExchangeAttachResult
import com.sza.fastmediasorter.domain.model.ExchangeAttachment
import com.sza.fastmediasorter.domain.model.ExchangeAttachmentState
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryListing
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryRules
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryView
import com.sza.fastmediasorter.domain.model.ExchangeListedResource
import com.sza.fastmediasorter.domain.model.ExchangePinAttempt
import com.sza.fastmediasorter.domain.model.ExchangeResourceAccess
import com.sza.fastmediasorter.domain.model.ExchangeResourceDefaults
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceIdentity
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.AddResourceUseCase
import com.sza.fastmediasorter.domain.usecase.SmbOperationsUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The directory surface of S4116 phase 05 (contract DEVICE-EXCHANGE 9.1-9.3): the account's resources by device,
 * attaching the ones the user marks, keeping attached ones current, and showing what became of each. It never
 * deletes a resource - absence is not authority to destroy (9.3).
 *
 * A protected resource (17 items AG-AJ) is attached only through [attachProtected]: the PIN is proven at its
 * owner first and kept only once the owner accepted it.
 */
@Singleton
@Suppress("LongParameterList")
class AttachExchangeResourcesUseCase {

    private val syncMutex = Mutex()

    // Guarded by [syncMutex] and emptied with every pass: folders of one share repeat the same addresses.
    private val savedInPass = HashMap<SavedAccess, String>()

    @Volatile
    private var lastObserved: ObservedPass? = null

    internal var elapsedMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }

    private val directory: ExchangeDirectoryRepository
    private val accounts: DeviceExchangeAccountRepository
    private val resources: ResourceRepository
    private val addResource: AddResourceUseCase
    private val credentials: SmbOperationsUseCase
    private val settings: SettingsRepository
    private val capabilities: CapabilityAvailability
    private val pinStore: ExchangeResourcePinStore
    private val verifyPin: VerifyExchangePinUseCase
    private val peers: ExchangeResourcePeerStore
    private val circleStore: DeviceExchangeCircleStore?

    @Inject
    constructor(
        directory: ExchangeDirectoryRepository,
        accounts: DeviceExchangeAccountRepository,
        resources: ResourceRepository,
        addResource: AddResourceUseCase,
        credentials: SmbOperationsUseCase,
        settings: SettingsRepository,
        capabilities: CapabilityAvailability,
        pinStore: ExchangeResourcePinStore,
        verifyPin: VerifyExchangePinUseCase,
        peers: ExchangeResourcePeerStore,
        circleStore: DeviceExchangeCircleStore,
    ) {
        this.directory = directory
        this.accounts = accounts
        this.resources = resources
        this.addResource = addResource
        this.credentials = credentials
        this.settings = settings
        this.capabilities = capabilities
        this.pinStore = pinStore
        this.verifyPin = verifyPin
        this.peers = peers
        this.circleStore = circleStore
    }

    internal constructor(
        directory: ExchangeDirectoryRepository,
        accounts: DeviceExchangeAccountRepository,
        resources: ResourceRepository,
        addResource: AddResourceUseCase,
        credentials: SmbOperationsUseCase,
        settings: SettingsRepository,
        capabilities: CapabilityAvailability,
        pinStore: ExchangeResourcePinStore,
        verifyPin: VerifyExchangePinUseCase,
        peers: ExchangeResourcePeerStore,
    ) {
        this.directory = directory
        this.accounts = accounts
        this.resources = resources
        this.addResource = addResource
        this.credentials = credentials
        this.settings = settings
        this.capabilities = capabilities
        this.pinStore = pinStore
        this.verifyPin = verifyPin
        this.peers = peers
        this.circleStore = null
    }

    /**
     * The live directory; a listing is first applied to the attached resources as by [sync]. Presence updates of
     * several devices come in bursts, so a burst is applied once, in its last state, however many surfaces watch.
     */
    fun observe(): Flow<ExchangeDirectoryView> = flow {
        val watcher = Any()
        emitAll(
            combine(directory.observe(playableModes()), verifyPin.refusals) { listing, refused -> listing to refused }
                .latestPerWindow(BURST_SETTLE_MS, SYNC_INTERVAL_MS)
                .map { (listing, refused) -> syncObserved(watcher, listing, refused) }
        )
    }.onCompletion { lastObserved = null }

    /** Restarts the active directory streams so newly re-sealed peer records can be fetched. */
    fun refresh() = directory.refresh()

    /**
     * Replaces the access of every attached resource whose record changed it, attaches what an auto-attach entry
     * lists (item AD), and judges each attached resource by section 9.3.
     */
    suspend fun sync(listing: ExchangeDirectoryListing): ExchangeDirectoryView = exclusively { syncLocked(listing) }

    // Every watcher receives the same directory change, and the pass one of them ran answers the others. A watcher
    // that already had that answer brings a new event, which runs again so a failed write is retried.
    private suspend fun syncObserved(
        watcher: Any,
        listing: ExchangeDirectoryListing,
        refused: Set<ExchangeBinding>,
    ): ExchangeDirectoryView = syncMutex.withLock {
        val input = ObservedInput(listing, refused, accounts.entries.first())
        val shared = lastObserved?.takeIf { last ->
            last.input == input && elapsedMs() - last.atMs < SYNC_INTERVAL_MS && last.servedTo.add(watcher)
        }
        shared?.view ?: pass { syncLocked(listing) }.also {
            lastObserved = ObservedPass(input, it, elapsedMs(), hashSetOf(watcher))
        }
    }

    // Whatever runs here may change what an observed pass answered, so that answer is not shared any longer.
    private suspend fun <T> exclusively(block: suspend () -> T): T = syncMutex.withLock {
        lastObserved = null
        pass(block)
    }

    private suspend fun <T> pass(block: suspend () -> T): T = try {
        block()
    } finally {
        savedInPass.clear()
    }

    private suspend fun syncLocked(listing: ExchangeDirectoryListing): ExchangeDirectoryView {
        val entries = accounts.entries.first()
        val listedIdentities = listedIdentities(listing, entries)
        attached().forEach { bound ->
            refresh(bound, listing, entries, listedIdentities)
            forgetPinWhenGone(bound, listing)
        }
        val liveEntries = entries.filter(DeviceExchangeAccountEntry::isLive)
        val automatic = liveEntries.filter(DeviceExchangeAccountEntry::autoAttach).mapTo(HashSet()) { it.identity }
        val personal = personalSourceKeys(liveEntries)
        val unbound = listing.devices.flatMap { it.resources }.filter { item ->
            item.access == ExchangeResourceAccess.ATTACHABLE && (
                item.sourceKey in automatic ||
                    (item.sourceKey in personal && item.circleVerified)
                )
        }
        if (unbound.isNotEmpty()) attachLocked(unbound, entries, includeSubfolders = true, listing = listing)
        val refused = verifyPin.refusals.value
        val signIn = liveEntries.filterNot(DeviceExchangeAccountEntry::pinCapable).mapTo(HashSet()) { it.identity }
        val sourceEntries = liveEntries.associateBy(DeviceExchangeAccountEntry::identity)
        return ExchangeDirectoryView(
            listing,
            attached().map { it.toAttachment(listing, refused) },
            signIn,
            sourceEntries
        )
    }

    /**
     * Attaches [items] that need no PIN, skipping any already attached under the same binding (9.8). A protected
     * item is not attached here: its binding comes back in [ExchangeAttachResult.needPin].
     */
    suspend fun attach(
        items: List<ExchangeListedResource>,
        includeSubfolders: Boolean = true,
    ): ExchangeAttachResult = exclusively {
        attachLocked(items, accounts.entries.first(), includeSubfolders, listing = null)
    }

    /**
     * Attaches the protected [item] with [pin]. The PIN is presented to the resource's owner through a session of
     * its own; only an accepted PIN is kept and only then is the resource added (17 item AJ).
     */
    suspend fun attachProtected(
        item: ExchangeListedResource,
        pin: String,
        includeSubfolders: Boolean = true,
    ): ExchangePinAttempt {
        val access = usableAccess(item)
        val proven = access?.let { verifyPin(it, pin) } ?: ExchangePinAttempt.FAILED
        return if (access != null && proven == ExchangePinAttempt.ACCEPTED) {
            exclusively { keepAndAddLocked(item, access, pin, includeSubfolders) }
        } else {
            proven
        }
    }

    /** Replaces the PIN of an attached resource once the owner accepts the new one (17 item AI). */
    suspend fun renewPin(item: ExchangeListedResource, pin: String): ExchangePinAttempt {
        val binding = ExchangeBinding(item.sourceKey, item.record.resourceId)
        // No usable access means the owner is offline: nothing was proven either way.
        val proven = usableAccess(item)?.let { verifyPin(it, pin) } ?: ExchangePinAttempt.UNREACHABLE
        if (proven == ExchangePinAttempt.ACCEPTED) {
            if (!pinStore.save(binding, pin)) return ExchangePinAttempt.FAILED
            lastObserved = null
            verifyPin.accepted(binding)
        }
        return proven
    }

    private suspend fun attachLocked(
        items: List<ExchangeListedResource>,
        entries: List<DeviceExchangeAccountEntry>,
        includeSubfolders: Boolean = true,
        listing: ExchangeDirectoryListing? = null,
    ): ExchangeAttachResult {
        val existingResources = resources.getAllResourcesSync().toMutableList()
        val held = existingResources.mapNotNull { it.bindingOrNull() }.toHashSet()
        val fresh = items
            .filterNot { ExchangeBinding(it.sourceKey, it.record.resourceId) in held }
            .distinctBy { ExchangeBinding(it.sourceKey, it.record.resourceId) }
        val (protectedItems, open) = fresh.partition { it.access == ExchangeResourceAccess.PIN_REQUIRED }
        val defaults = defaults()
        val state = BatchAttachState(existingResources, listing, entries)
        for (item in open) {
            processOpenItem(item, entries, defaults, includeSubfolders, state)
        }
        val addResult = if (state.made.isEmpty()) null else addResource.addMultiple(state.made).getOrNull()
        val added = addResult?.addedCount ?: 0
        val failed = open.size - added - state.joined
        if (failed > 0) Timber.i("AttachExchangeResourcesUseCase: %d of %d not attached", failed, open.size)
        return ExchangeAttachResult(
            attached = added + state.joined,
            alreadyAttached = items.size - fresh.size,
            failed = failed,
            needPin = protectedItems.map { ExchangeBinding(it.sourceKey, it.record.resourceId) },
            createdResourceIds = addResult?.createdResourceIds.orEmpty(),
        )
    }

    private suspend fun processOpenItem(
        item: ExchangeListedResource,
        entries: List<DeviceExchangeAccountEntry>,
        defaults: ExchangeResourceDefaults,
        includeSubfolders: Boolean,
        state: BatchAttachState,
    ) {
        val access = ExchangeAttachPlanner.access(item, endpointOf(item.sourceKey, entries))
        val credentialsId = access?.let { saveCredentials(it) }
        if (access == null || credentialsId == null) return
        val identity = ExchangeAttachPlanner.identity(item, access)
        val existingIndex = identity?.let { wanted ->
            state.existing.indexOfFirst { ResourceIdentity.of(it) == wanted }
        } ?: -1
        if (existingIndex >= 0) {
            joinExistingInBatch(state, existingIndex, item, access, credentialsId)
        } else if (identity != null && identity in state.madeIndexByIdentity) {
            val madeIdx = state.madeIndexByIdentity.getValue(identity)
            val merged = ExchangeAttachPlanner.joined(state.made[madeIdx], item, access, credentialsId)
            if (merged != null) state.made[madeIdx] = merged
            state.joined++
        } else {
            val created = ExchangeAttachPlanner.newResource(item, access, credentialsId, defaults, includeSubfolders)
            state.made += created
            if (identity != null) state.madeIndexByIdentity[identity] = state.made.lastIndex
        }
    }

    private suspend fun joinExistingInBatch(
        state: BatchAttachState,
        existingIndex: Int,
        item: ExchangeListedResource,
        access: ExchangeAttachPlanner.Access,
        credentialsId: String,
    ) {
        val existing = state.existing[existingIndex]
        val rebindGone = shouldRebindGone(existing, item, state.listing, state.entries)
        // A folder listed again brings its row back: only a removed computer hides an exchange row.
        val updated = ExchangeAttachPlanner.joined(existing, item, access, credentialsId, rebindGone)
            ?: existing.takeIf { it.isHidden }
        updated?.copy(isHidden = false)?.let {
            resources.updateResource(it)
            state.existing[existingIndex] = it
        }
        state.joined++
    }

    private fun shouldRebindGone(
        existing: MediaResource,
        item: ExchangeListedResource,
        listing: ExchangeDirectoryListing?,
        entries: List<DeviceExchangeAccountEntry>,
    ): Boolean {
        val existingAccount = existing.exchangeAccount
        val existingId = existing.exchangeResourceId
        val accountDeadOrRemoved = existingAccount != null &&
            existingAccount != ExchangeDirectorySource.DRIVE_SOURCE &&
            entries.none { it.identity == existingAccount && it.isLive }
        val goneInListing = existingAccount != null &&
            existingId != null &&
            listing != null &&
            ExchangeDirectoryRules.attachmentState(listing, existingAccount, existingId) ==
            ExchangeAttachmentState.NO_LONGER_PUBLISHED
        val replacedSameAccount = existingAccount == item.sourceKey &&
            existingId != null &&
            existingId != item.record.resourceId &&
            !existing.isAvailable
        return accountDeadOrRemoved || goneInListing || replacedSameAccount
    }

    private suspend fun usableAccess(item: ExchangeListedResource): ExchangeAttachPlanner.Access? =
        ExchangeAttachPlanner.access(item, endpointOf(item.sourceKey, accounts.entries.first()))
            ?.takeIf { it.proofRoot != null }

    private suspend fun keepAndAddLocked(
        item: ExchangeListedResource,
        access: ExchangeAttachPlanner.Access,
        pin: String,
        includeSubfolders: Boolean = true,
    ): ExchangePinAttempt {
        val binding = ExchangeBinding(item.sourceKey, item.record.resourceId)
        if (attached().any { it.binding() == binding }) {
            return if (pinStore.save(binding, pin)) {
                verifyPin.accepted(binding)
                ExchangePinAttempt.ACCEPTED
            } else {
                ExchangePinAttempt.FAILED
            }
        }
        val credentialsId = if (pinStore.save(binding, pin)) saveCredentials(access) else null
        val added = credentialsId?.let { id ->
            if (joinLocked(item, access, id)) {
                1
            } else {
                val resource = ExchangeAttachPlanner.newResource(item, access, id, defaults(), includeSubfolders)
                addResource.addMultiple(listOf(resource)).getOrNull()?.addedCount
            }
        } ?: 0
        if (added > 0) verifyPin.accepted(binding) else pinStore.forget(binding)
        return if (added > 0) ExchangePinAttempt.ACCEPTED else ExchangePinAttempt.FAILED
    }

    // DEVICE-EXCHANGE 17 item AI: a PIN is cleared once the resource shows "no longer published". The resource
    // itself stays (9.3); if its producer publishes it again, the PIN is asked for again.
    private suspend fun forgetPinWhenGone(bound: MediaResource, listing: ExchangeDirectoryListing) {
        val binding = bound.binding()
        val state = ExchangeDirectoryRules.attachmentState(listing, binding.sourceKey, binding.resourceId)
        val gone = state == ExchangeAttachmentState.NO_LONGER_PUBLISHED
        // Every directory emission passes here, so a binding that holds nothing costs no preferences write.
        if (gone && pinStore.pin(binding) != null) pinStore.forget(binding)
    }

    private suspend fun refresh(
        bound: MediaResource,
        listing: ExchangeDirectoryListing,
        entries: List<DeviceExchangeAccountEntry>,
        listedIdentities: Set<ResourceIdentity>,
    ) {
        val binding = bound.binding()
        val listed = listing.resource(binding.sourceKey, binding.resourceId)
        if (listed != null) {
            refreshListed(bound, listed, entries)
        } else {
            markMissing(bound, listing, entries, listedIdentities)
        }
    }

    private suspend fun refreshListed(
        bound: MediaResource,
        listed: ExchangeListedResource,
        entries: List<DeviceExchangeAccountEntry>,
    ) {
        val binding = bound.binding()
        peers.rememberPeer(binding, listed.record.deviceId)
        val reopened = peers.setWithdrawn(binding, false)
        val access = ExchangeAttachPlanner.access(listed, endpointOf(listed.sourceKey, entries))
        val credentialsId = access?.let { saveCredentials(it) }
        val refreshed = if (access != null && credentialsId != null) {
            ExchangeAttachPlanner.refreshed(
                bound = bound,
                access = access,
                credentialsId = credentialsId,
                entryHost = endpointOf(binding.sourceKey, entries)?.host,
                deviceName = listed.deviceName,
                restoreAvailable = listed.online,
            )
        } else {
            null
        }
        if (refreshed != null || reopened || bound.isHidden) {
            resources.updateResource((refreshed ?: bound).copy(isHidden = false))
        }
    }

    // A source that was not read proves nothing, so such a row keeps what is already known about it. A withdrawn
    // folder stays listed and says so; a removed computer's rows are hidden, never deleted (9.3).
    private suspend fun markMissing(
        bound: MediaResource,
        listing: ExchangeDirectoryListing,
        entries: List<DeviceExchangeAccountEntry>,
        listedIdentities: Set<ResourceIdentity>,
    ) {
        val binding = bound.binding()
        val accountDeadOrRemoved = binding.sourceKey != ExchangeDirectorySource.DRIVE_SOURCE &&
            entries.none { it.identity == binding.sourceKey && it.isLive }
        val state = ExchangeDirectoryRules.attachmentState(listing, binding.sourceKey, binding.resourceId)
        val boundIdentity = ResourceIdentity.of(bound)
        val replacedByAnother = boundIdentity != null && boundIdentity in listedIdentities
        val withdrawn = accountDeadOrRemoved ||
            (state == ExchangeAttachmentState.NO_LONGER_PUBLISHED && !replacedByAnother)
        if (!withdrawn) return
        val hidden = if (accountDeadOrRemoved) bound.isHidden else isProducerRemoved(bound, listing, entries)
        val changed = peers.setWithdrawn(binding, true)
        val marked = bound.copy(isAvailable = false, isHidden = hidden)
        if (changed || marked != bound) resources.updateResource(marked)
    }

    // A guest is shown no device records (item BD) and the Drive channel expires them, so neither proves a removal.
    private fun isProducerRemoved(
        bound: MediaResource,
        listing: ExchangeDirectoryListing,
        entries: List<DeviceExchangeAccountEntry>,
    ): Boolean {
        val binding = bound.binding()
        val entry = entries.firstOrNull { it.identity == binding.sourceKey }
        return entry != null &&
            entry.accountKind != DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST &&
            ExchangeDirectoryRules.producerRemoved(
                listing,
                binding.sourceKey,
                peers.peerDeviceId(binding),
                bound.exchangeDeviceName,
            )
    }

    private fun listedIdentities(
        listing: ExchangeDirectoryListing,
        entries: List<DeviceExchangeAccountEntry>,
    ): Set<ResourceIdentity> = listing.devices
        .flatMap { it.resources }
        .filter { it.access == ExchangeResourceAccess.ATTACHABLE }
        .mapNotNull { item ->
            val access = ExchangeAttachPlanner.access(item, endpointOf(item.sourceKey, entries))
            access?.let { ExchangeAttachPlanner.identity(item, it) }
        }
        .toHashSet()

    // Credentials are looked up per host:port at connect time, so every path of the share needs its own row.
    private suspend fun saveCredentials(access: ExchangeAttachPlanner.Access): String? {
        val username = access.payload.username
        val password = access.payload.password.orEmpty()
        val ids = access.credentialHosts.map { path ->
            val wanted = SavedAccess(path, username, password)
            savedInPass[wanted] ?: credentials.saveSftpCredentials(path.host, path.port, username, password)
                .getOrNull()
                ?.also { savedInPass[wanted] = it }
        }
        return ids.firstOrNull()
    }

    /**
     * Item BB: one folder is one record. When a record of the same identity already holds the folder - imported
     * from a code, or attached through another entry - [item] adds its channels to it and no second record is made.
     */
    private suspend fun joinLocked(
        item: ExchangeListedResource,
        access: ExchangeAttachPlanner.Access,
        credentialsId: String,
    ): Boolean {
        val identity = ExchangeAttachPlanner.identity(item, access)
        val existing = identity?.let { wanted ->
            resources.getAllResourcesSync().firstOrNull { ResourceIdentity.of(it) == wanted }
        }
        val entries = accounts.entries.first()
        val rebindGone = existing != null && shouldRebindGone(existing, item, listing = null, entries = entries)
        existing
            ?.let {
                ExchangeAttachPlanner.joined(it, item, access, credentialsId, rebindGone)
                    ?: it.takeIf(MediaResource::isHidden)
            }
            ?.let { resources.updateResource(it.copy(isHidden = false)) }
        return existing != null
    }

    private suspend fun attached(): List<MediaResource> = resources.getAllResourcesSync()
        .filter { it.exchangeAccount != null && it.exchangeResourceId != null }

    private fun MediaResource.bindingOrNull(): ExchangeBinding? {
        val account = exchangeAccount
        val resourceId = exchangeResourceId
        return if (account != null && resourceId != null) ExchangeBinding(account, resourceId) else null
    }

    private fun MediaResource.binding() =
        ExchangeBinding(checkNotNull(exchangeAccount), checkNotNull(exchangeResourceId))

    private data class SavedAccess(val endpoint: HostPort, val username: String, val password: String)

    private data class ObservedInput(
        val listing: ExchangeDirectoryListing,
        val refused: Set<ExchangeBinding>,
        val entries: List<DeviceExchangeAccountEntry>,
    )

    private class ObservedPass(
        val input: ObservedInput,
        val view: ExchangeDirectoryView,
        val atMs: Long,
        val servedTo: MutableSet<Any>,
    )

    private class BatchAttachState(
        val existing: MutableList<MediaResource>,
        val listing: ExchangeDirectoryListing?,
        val entries: List<DeviceExchangeAccountEntry>,
    ) {
        val made = mutableListOf<MediaResource>()
        val madeIndexByIdentity = mutableMapOf<ResourceIdentity, Int>()
        var joined: Int = 0
    }

    private suspend fun MediaResource.toAttachment(
        listing: ExchangeDirectoryListing,
        refused: Set<ExchangeBinding>,
    ): ExchangeAttachment {
        val binding = binding()
        val state = ExchangeDirectoryRules.attachmentState(listing, binding.sourceKey, binding.resourceId)
        val stored = pinStore.pin(binding) != null
        val listedAsProtected = listing.resource(binding.sourceKey, binding.resourceId)?.record?.pinProtected == true
        val pin = when {
            stored && binding !in refused -> AttachmentPin.SAVED
            stored || listedAsProtected -> AttachmentPin.NEEDED
            else -> AttachmentPin.NONE
        }
        return ExchangeAttachment(id, name, binding, state, pin)
    }

    private suspend fun personalSourceKeys(entries: List<DeviceExchangeAccountEntry>): Set<String> {
        val store = circleStore ?: return emptySet()
        return entries.filter { entry ->
            val state = store.state(entry.deviceId)
            state.mode == CircleMode.PERSONAL && state.identity != null
        }.mapTo(HashSet()) { it.identity }
    }

    private fun endpointOf(sourceKey: String, entries: List<DeviceExchangeAccountEntry>): HostPort? =
        entries.firstOrNull { it.identity == sourceKey }?.let { HostPort(it.host, it.port) }

    private suspend fun defaults(): ExchangeResourceDefaults {
        val current = settings.getSettings().first()
        return ExchangeResourceDefaults(
            displayMode = if (current.defaultGridMode) DisplayMode.GRID else DisplayMode.LIST,
            sortMode = current.defaultSortMode,
            slideshowInterval = current.slideshowInterval,
            supportedMediaTypes = if (current.allFiles) {
                MediaType.entries.toSet()
            } else {
                buildSet {
                    if (current.supportImages) add(MediaType.IMAGE)
                    if (current.supportVideos) add(MediaType.VIDEO)
                    if (current.supportAudio) add(MediaType.AUDIO)
                    if (current.supportGifs) add(MediaType.GIF)
                }
            },
        )
    }

    // A build without the streams player plays no broadcast mode; marking them unsupported is section 9.1.
    private fun playableModes(): Set<String> =
        if (capabilities.isStreamsAvailable()) BroadcastMode.entries.mapTo(HashSet()) { it.name } else emptySet()

    private companion object {
        // Short enough that an opened directory still answers at once.
        const val BURST_SETTLE_MS = 250L
        const val SYNC_INTERVAL_MS = 1_000L
    }
}
