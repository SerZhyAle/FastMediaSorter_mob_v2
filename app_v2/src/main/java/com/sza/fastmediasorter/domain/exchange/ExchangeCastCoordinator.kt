package com.sza.fastmediasorter.domain.exchange

import com.sza.fastmediasorter.broadcast.BroadcastMode
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.notification.ExchangeCastNotifier
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorDto
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorParser
import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointCodec
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastAnnouncer
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCastCodec
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealedContentOpener
import com.sza.fastmediasorter.data.remote.exchange.LiveControlLookup
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.settings.RemoteScheduleConsentStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeCastAction
import com.sza.fastmediasorter.domain.model.ExchangeCastOffer
import com.sza.fastmediasorter.domain.model.ExchangeCastReceiverMachine
import com.sza.fastmediasorter.domain.model.ExchangeCastResult
import com.sza.fastmediasorter.domain.model.ExchangeCastRules
import com.sza.fastmediasorter.domain.model.ExchangeCastTarget
import com.sza.fastmediasorter.domain.model.ExchangeEndpointPair
import com.sza.fastmediasorter.domain.player.BackgroundPlaybackActivity
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSession
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConsentPolicy
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.streams.ImportStreamBroadcastUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cast through the exchange (contract DEVICE-EXCHANGE 7.8, S4116 phase 07), both halves, on the outgoing entry's
 * one control stream ([SftpServerTunnelManager]). As a receiver it holds that stream while streams are on, or remote
 * commands are listened for, and an outgoing entry exists; it acts on a cast only while streams are on,
 * imports every offered broadcast as a live channel (9.5), and asks through a notification
 * unless the user chose "play at once". As a sender it lists the receivers on the same stream, so opening the
 * list never displaces the broadcast's control stream (7.3), and sends one `cast` per chosen receiver. Receiving
 * follows the outgoing entry whatever its kind; sending only one that may produce (19 item AO).
 *
 * Every other entry receives too (items AC and BM), each on its own control stream in
 * [ExchangeReceiverControlStreams]; an offer is opened with the entry it arrived on and answered on the same
 * stream, because a cast always comes from that entry's account (item R).
 */
// Both halves of cast meet here on purpose: they share the outgoing entry's control stream.
@Suppress("LongParameterList")
@Singleton
class ExchangeCastCoordinator internal constructor(
    private val tunnel: SftpServerTunnelManager,
    private val announcer: ExchangeBroadcastAnnouncer,
    private val accounts: DeviceExchangeAccountRepository,
    private val settings: SettingsRepository,
    private val capabilities: CapabilityAvailability,
    private val parser: BroadcastDescriptorParser,
    private val importBroadcast: ImportStreamBroadcastUseCase,
    private val notifier: ExchangeCastNotifier,
    private val sealed: ExchangeSealedContentOpener,
    private val receivers: ExchangeReceiverControlStreams,
    private val remoteControl: RemoteControlRepository,
    @ApplicationScope private val scope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val playbackActive: StateFlow<Boolean> = BackgroundPlaybackActivity.active,
    initialForeground: Boolean = false,
    private val scheduleAccepting: Flow<Boolean> = MutableStateFlow(false),
) {

    @Inject
    constructor(
        tunnel: SftpServerTunnelManager,
        announcer: ExchangeBroadcastAnnouncer,
        accounts: DeviceExchangeAccountRepository,
        settings: SettingsRepository,
        capabilities: CapabilityAvailability,
        parser: BroadcastDescriptorParser,
        importBroadcast: ImportStreamBroadcastUseCase,
        notifier: ExchangeCastNotifier,
        sealed: ExchangeSealedContentOpener,
        receivers: ExchangeReceiverControlStreams,
        remoteControl: RemoteControlRepository,
        scheduleConsent: RemoteScheduleConsentStore,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        tunnel = tunnel,
        announcer = announcer,
        accounts = accounts,
        settings = settings,
        capabilities = capabilities,
        parser = parser,
        importBroadcast = importBroadcast,
        notifier = notifier,
        sealed = sealed,
        receivers = receivers,
        remoteControl = remoteControl,
        scope = scope,
        ioDispatcher = ioDispatcher,
        playbackActive = BackgroundPlaybackActivity.active,
        initialForeground = false,
        scheduleAccepting = scheduleConsent.policy.map { it != RemoteScheduleConsentPolicy.NEVER },
    )

    private val started = AtomicBoolean(false)
    private val machine = ExchangeCastReceiverMachine()
    private val machineLock = Mutex()
    private val inForeground = MutableStateFlow(initialForeground)

    /** The streams may be held for remote commands alone; a cast is acted on only while Streams is on. */
    @Volatile
    private var castsOn = false

    /** The entry each offer read on a receive-only stream came on; an offer absent here came on the tunnel. */
    private val origins = ConcurrentHashMap<String, DeviceExchangeAccountEntry>()

    @Volatile
    private var producibleEntryKeys: Set<String> = emptySet()

    /**
     * A broadcast can be cast only through an outgoing entry, the one it is announced on (item AC), and never a
     * `guest` one, whose `cast` the server refuses (19 item AO).
     */
    val castAvailable: Flow<Boolean> = accounts.producer.map { it != null }.distinctUntilChanged()

    /** True while at least one non-guest account entry can send `cast` for a watched broadcast (item AO). */
    val anyCastAvailable: Flow<Boolean> = accounts.entries
        .map { entries ->
            producibleEntryKeys = entries.filter { it.mayProduce }.mapTo(HashSet()) { it.identity }
            producibleEntryKeys.isNotEmpty()
        }
        .distinctUntilChanged()

    /** Synchronous snapshot for UI command visibility: true when [entryKey] (or any entry if null) may cast. */
    fun canCastEntryNow(entryKey: String?): Boolean {
        val keys = producibleEntryKeys
        return if (entryKey.isNullOrBlank()) keys.isNotEmpty() else entryKey in keys
    }

    /** Every `cast-result` this device receives as a caster across outgoing and receive-only streams (item R). */
    val results: Flow<ExchangeCastResult> = merge(
        tunnel.controlEvents.mapNotNull(DeviceExchangeCastCodec::result),
        receivers.events.mapNotNull { DeviceExchangeCastCodec.result(it.envelope) },
    )

    private val receiverEntries = MutableStateFlow<List<DeviceExchangeAccountEntry>>(emptyList())

    /** Idempotent: a second call adds no second collector. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        val streamsOn = settings.getSettings()
            .map { app -> app.enableStreams && capabilities.isStreamsAvailable() }
            .distinctUntilChanged()
        // Listening for remote commands or accepting schedule-v1 requests holds control streams while active.
        // Per DEVICE-EXCHANGE item BM, drop idle background streams unless playback, share, or broadcast holds them.
        val wantStreams = combine(
            streamsOn,
            remoteControl.listening,
            scheduleAccepting,
        ) { streams, listening, schedules -> streams || listening || schedules }
        val canHoldStreams = combine(inForeground, playbackActive, tunnel.hasActiveProducer) { fg, playing, producing ->
            fg || playing || producing
        }
        val holdStreams = combine(wantStreams, canHoldStreams) { want, canHold -> want && canHold }
            .distinctUntilChanged()
        scope.launch { streamsOn.collect { castsOn = it } }
        scope.launch(ioDispatcher) { receivers.run(receiverEntries) }
        scope.launch(ioDispatcher) {
            combine(accounts.entries, holdStreams) { entries, on -> entries to on }
                .distinctUntilChanged()
                .collect { (entries, on) ->
                    val liveEntries = entries.filter(DeviceExchangeAccountEntry::isLive)
                    producibleEntryKeys = liveEntries.filter { it.mayProduce }.mapTo(HashSet()) { it.identity }
                    val outgoing = if (on) liveEntries.firstOrNull { it.outgoing } else null
                    val nonOutgoing = if (on) {
                        liveEntries
                            .filter { entry ->
                                !entry.outgoing && (outgoing == null || entry.deviceId != outgoing.deviceId)
                            }
                            .distinctBy(DeviceExchangeAccountEntry::deviceId)
                    } else {
                        emptyList()
                    }
                    if (outgoing != null) {
                        receivers.relinquish(outgoing.identity, outgoing.deviceId)
                    }
                    tunnel.setReceiving(outgoing?.identity)
                    receiverEntries.value = nonOutgoing
                }
        }
        scope.launch(ioDispatcher) { tunnel.controlEvents.collect { onControl(null, it) } }
        scope.launch(ioDispatcher) { receivers.events.collect { onControl(it.entry, it.envelope) } }
    }

    /** Wakes any control-stream reconnect loop sleeping in backoff when the app returns to the foreground. */
    fun onForeground() {
        inForeground.value = true
        tunnel.wakeReconnect()
        receivers.wakeReconnect()
    }

    /** Marks the app backgrounded so idle control streams send bye immediately instead of waiting for expiry. */
    fun onBackground() {
        inForeground.value = false
    }

    /** [origin] is the entry of the receive-only stream [envelope] was read on; null for the tunnel. */
    private suspend fun onControl(origin: DeviceExchangeAccountEntry?, envelope: DeviceExchangeEnvelope) {
        if (!castsOn) return
        DeviceExchangeCastCodec.offer(envelope)?.let { onOffer(it, origin) }
        DeviceExchangeCastCodec.stoppedBroadcastId(envelope)?.let { id ->
            perform(machineLock.withLock { machine.onStopped(id) }, null)
            origins.remove(id)
        }
    }

    /** The user's answer from the notification; never throws, an offer withdrawn meanwhile sends nothing. */
    suspend fun answer(broadcastId: String, accepted: Boolean) = withContext(ioDispatcher) {
        perform(machineLock.withLock { machine.onUserAnswer(broadcastId, accepted) }, null)
    }

    /**
     * The receivers that can play the announced broadcast (amendment E), read with one `list` on the live control
     * stream; null when nothing is announced or no control stream answered in time.
     */
    suspend fun castTargets(): List<ExchangeCastTarget>? = withContext(ioDispatcher) {
        val descriptor = announcer.announcedDescriptor
        val own = accounts.producer.first()?.deviceId
        if (descriptor == null || own == null) return@withContext null
        withTimeoutOrNull(LIST_TIMEOUT_MS) { listOnControl() }
            ?.let { ExchangeCastRules.castTargets(it.devices, own, endpointPairs(descriptor)) }
    }

    // The answer arrives on a shared flow without replay, so the collector is in place before `list` is written.
    private suspend fun listOnControl(): DeviceExchangeDirectory? = coroutineScope {
        val answer = async(start = CoroutineStart.UNDISPATCHED) {
            tunnel.controlEvents.first { it.type == DeviceExchangeEnvelope.TYPE_DIRECTORY }
        }
        if (tunnel.sendControl(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST))) {
            DeviceExchangeDirectory.from(answer.await())
        } else {
            answer.cancel()
            null
        }
    }

    /** Sends one `cast` of the announced broadcast per receiver (7.8); the number actually written. */
    suspend fun cast(receiverDeviceIds: List<String>): Int = withContext(ioDispatcher) {
        val broadcastId = announcer.announcedBroadcastId ?: return@withContext 0
        receiverDeviceIds.count { tunnel.sendControl(DeviceExchangeCastCodec.cast(broadcastId, it)) }
    }

    /**
     * Compatible receivers for another device's live [broadcastId] on [entryKey] (7.8, item E). Excludes this
     * device and the broadcaster itself; null when no producing entry or directory is reachable.
     */
    suspend fun castTargetsForBroadcast(
        broadcastId: String,
        entryKey: String?,
        descriptorJson: String? = null,
        fallbackEndpoints: List<ExchangeEndpointPair> = emptyList(),
        fallbackSourceDeviceId: String? = null,
    ): List<ExchangeCastTarget>? = withContext(ioDispatcher) {
        val entry = resolveProducerEntry(entryKey) ?: return@withContext null
        val directory = fetchDirectory(entry) ?: return@withContext null
        val liveRecord = directory.broadcasts.firstOrNull { it.broadcastId == broadcastId }
        val parsedDescriptor = descriptorJson?.let(::parseDescriptorDto)
        val liveDescriptor = liveRecord?.descriptorJson?.let(::parseDescriptorDto)
        val endpoints = when {
            parsedDescriptor != null -> endpointPairs(parsedDescriptor)
            liveDescriptor != null -> endpointPairs(liveDescriptor)
            liveRecord != null && fallbackEndpoints.isNotEmpty() ->
                fallbackEndpoints.map { it.copy(mode = liveRecord.mode.ifBlank { it.mode }) }
            else -> fallbackEndpoints
        }
        if (endpoints.isEmpty()) return@withContext emptyList()
        val broadcasterId = liveRecord?.deviceId ?: parsedDescriptor?.sourceId ?: fallbackSourceDeviceId
        ExchangeCastRules.castTargets(directory.devices, entry.deviceId, endpoints)
            .filter { it.deviceId != broadcasterId }
    }

    /** Compatible receivers for the broadcast currently playing in [session]. */
    suspend fun castTargetsForSession(session: BroadcastPlaybackSession): List<ExchangeCastTarget>? {
        val broadcastId = session.broadcastId ?: return null
        val fallbackMode = modeFromMediaKind(session.source.mediaKind)
        val fallbackEndpoints = BroadcastEndpointCodec.decodeMetadata(session.source.broadcastEndpoints)
            ?.map { ExchangeEndpointPair(it.mode ?: fallbackMode, it.transport) }
            .orEmpty()
        return castTargetsForBroadcast(
            broadcastId = broadcastId,
            entryKey = session.entryKey,
            fallbackEndpoints = fallbackEndpoints,
            fallbackSourceDeviceId = session.source.sourceDeviceId,
        )
    }

    /** Sends one `cast` of a watched [broadcastId] per receiver on [entryKey]'s control stream (7.8). */
    suspend fun castBroadcast(
        broadcastId: String,
        entryKey: String?,
        receiverDeviceIds: List<String>,
    ): Int = withContext(ioDispatcher) {
        val entry = resolveProducerEntry(entryKey) ?: return@withContext 0
        receiverDeviceIds.count { receiverId ->
            sendControlFor(entry, DeviceExchangeCastCodec.cast(broadcastId, receiverId))
        }
    }

    private suspend fun resolveProducerEntry(entryKey: String?): DeviceExchangeAccountEntry? {
        val entries = accounts.entries.first()
        producibleEntryKeys = entries.filter { it.mayProduce }.mapTo(HashSet()) { it.identity }
        return if (entryKey.isNullOrBlank()) {
            entries.firstOrNull { it.outgoing && it.mayProduce } ?: entries.firstOrNull { it.mayProduce }
        } else {
            entries.firstOrNull { it.identity == entryKey && it.mayProduce }
        }
    }

    private suspend fun fetchDirectory(entry: DeviceExchangeAccountEntry): DeviceExchangeDirectory? =
        if (isTunnelEntry(entry)) {
            withTimeoutOrNull(LIST_TIMEOUT_MS) { listOnControl() }
                ?: tunnel.liveDirectory.value?.takeIf { it.identity == entry.identity }?.directory
        } else {
            val live = (receivers.lookupControl(entry.identity) as? LiveControlLookup.Live)?.stream
            if (live == null) {
                null
            } else {
                try {
                    withTimeoutOrNull(LIST_TIMEOUT_MS) {
                        live.request(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST), DIRECTORY_ANSWERS)
                            .takeIf { it.type == DeviceExchangeEnvelope.TYPE_DIRECTORY }
                            ?.let(DeviceExchangeDirectory::from)
                    }
                } catch (e: IOException) {
                    Timber.i(e, "ExchangeCastCoordinator: directory list failed on receive-only stream")
                    null
                }
            }
        }

    private fun sendControlFor(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope): Boolean =
        if (isTunnelEntry(entry)) tunnel.sendControl(envelope) else receivers.send(entry.identity, envelope)

    private fun isTunnelEntry(entry: DeviceExchangeAccountEntry): Boolean =
        entry.outgoing || tunnel.ownsControl(entry.identity, entry.deviceId)

    private fun parseDescriptorDto(descriptorJson: String): BroadcastDescriptorDto? =
        (parser.parseDetailed(descriptorJson) as? BroadcastDescriptorParser.ParseOutcome.Valid)?.dto

    private fun modeFromMediaKind(mediaKind: String): String = when (mediaKind.trim().uppercase()) {
        MEDIA_KIND_AUDIO -> BroadcastMode.AUDIO_ONLY.name
        else -> BroadcastMode.VIDEO_AUDIO.name
    }

    private suspend fun onOffer(received: ExchangeCastOffer, origin: DeviceExchangeAccountEntry?) {
        if (origin != null) origins[received.broadcastId] = origin else origins.remove(received.broadcastId)
        // 27 item DK: the offered record's box is opened into its endpoints before anything imports it.
        val entry = origin ?: tunnel.liveEntry ?: accounts.outgoingEntry()
        val record = entry?.let { sealed.openCast(it, received.record) }
            ?: received.record.copy(sealed = null)
        val offer = received.copy(record = record)
        val dto = (parser.parseDetailed(offer.record.descriptorJson) as? BroadcastDescriptorParser.ParseOutcome.Valid)
            ?.dto
        if (dto != null) importBroadcast(offer.record.descriptorJson)
        val playAtOnce = settings.getSettings().first().streamsCastPlayAtOnce
        val actions = machineLock.withLock { machine.onOffer(offer, playable = dto != null, playAtOnce = playAtOnce) }
        perform(actions, dto?.url)
    }

    private suspend fun perform(actions: List<ExchangeCastAction>, playUrl: String?) {
        actions.forEach { action ->
            when (action) {
                is ExchangeCastAction.Answer -> {
                    val answer = DeviceExchangeCastCodec.answer(action.broadcastId, action.accepted, action.reason)
                    val origin = origins[action.broadcastId]
                    val sent = origin?.let { receivers.send(it.identity, answer) } ?: tunnel.sendControl(answer)
                    if (!sent) Timber.i("ExchangeCastCoordinator: cast answer not sent, no control stream")
                }
                is ExchangeCastAction.Ask -> playUrl?.let { url -> notify(action.offer, url, asking = true) }
                is ExchangeCastAction.Play -> playUrl?.let { url -> notify(action.offer, url, asking = false) }
                is ExchangeCastAction.Dismiss -> notifier.dismiss(action.broadcastId)
            }
        }
    }

    private fun notify(offer: ExchangeCastOffer, url: String, asking: Boolean) {
        val title = offer.record.title
        val from = offer.fromDeviceId
        val shown = if (asking) {
            notifier.ask(offer.broadcastId, from, title, url)
        } else {
            notifier.accepted(offer.broadcastId, from, title, url)
        }
        if (!shown) Timber.i("ExchangeCastCoordinator: the cast could not be shown")
    }

    private fun endpointPairs(descriptor: BroadcastDescriptorDto): List<ExchangeEndpointPair> =
        descriptor.getEffectiveEndpoints().map { ExchangeEndpointPair(it.mode ?: descriptor.mode, it.transport) }

    private companion object {
        const val LIST_TIMEOUT_MS = 10_000L
        const val MEDIA_KIND_AUDIO = "AUDIO"
        val DIRECTORY_ANSWERS = setOf(
            DeviceExchangeEnvelope.TYPE_DIRECTORY,
            DeviceExchangeEnvelope.TYPE_REFUSED,
        )
    }
}
