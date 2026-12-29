package com.sza.fastmediasorter.wear.data.wear

import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.getSystemService
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.sza.fastmediasorter.wear.MainActivity
import com.sza.fastmediasorter.wear.core.notification.WearUploadOutcomeNotifier
import com.sza.fastmediasorter.wear.data.repository.PhoneCompanionRepositoryImpl.Companion.PHONE_COMPANION_CAPABILITY
import com.sza.fastmediasorter.wear.data.repository.WearSendToReceiversRepository
import com.sza.fastmediasorter.wear.data.tourist.WearTouristSpotsReceiver
import com.sza.fastmediasorter.wear.data.tourist.WearTouristTilesReceiver
import com.sza.fastmediasorter.wear.data.wear.helpers.WearTransferOutcomeCoordinator
import com.sza.fastmediasorter.wear.di.ApplicationScope
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.listen.ListenRequestRegistry
import com.sza.fastmediasorter.wear.domain.listen.ListenRequester
import com.sza.fastmediasorter.wear.domain.listen.ListenSessionStateHolder
import com.sza.fastmediasorter.wear.domain.model.CameraSessionPayloadCodec
import com.sza.fastmediasorter.wear.domain.model.ImportResult
import com.sza.fastmediasorter.wear.domain.model.ListenRefusal
import com.sza.fastmediasorter.wear.domain.model.ListenSessionPayloadCodec
import com.sza.fastmediasorter.wear.domain.model.PhoneCameraSessionState
import com.sza.fastmediasorter.wear.domain.model.SosMode
import com.sza.fastmediasorter.wear.domain.model.WearBroadcastHandoffPayload
import com.sza.fastmediasorter.wear.domain.model.WearDestinationId
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelopeCodec
import com.sza.fastmediasorter.wear.domain.model.WearFileOpenRequest
import com.sza.fastmediasorter.wear.domain.model.WearFileReceiveResult
import com.sza.fastmediasorter.wear.domain.model.WearFileTransferAck
import com.sza.fastmediasorter.wear.domain.model.WearFileTransferMetadata
import com.sza.fastmediasorter.wear.domain.model.WearLaunchTarget
import com.sza.fastmediasorter.wear.domain.model.WearPlaybackCommand
import com.sza.fastmediasorter.wear.domain.model.WearSendToReceiversPayload
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.model.WearStreamPinsPayload
import com.sza.fastmediasorter.wear.domain.model.WearStreamTransferAck
import com.sza.fastmediasorter.wear.domain.model.WearStreamTransferPayload
import com.sza.fastmediasorter.wear.domain.model.WearSyncPayload
import com.sza.fastmediasorter.wear.domain.model.asSessionFailure
import com.sza.fastmediasorter.wear.domain.model.writeTo
import com.sza.fastmediasorter.wear.domain.repository.PhoneCameraSessionHolder
import com.sza.fastmediasorter.wear.domain.repository.PhoneCompanionRepository
import com.sza.fastmediasorter.wear.domain.repository.WearCastRepository
import com.sza.fastmediasorter.wear.domain.repository.WearFileReceiverRepository
import com.sza.fastmediasorter.wear.domain.sos.SosSyncBus
import com.sza.fastmediasorter.wear.domain.usecase.ApplyPhoneStreamMarksUseCase
import com.sza.fastmediasorter.wear.domain.usecase.CaptureAndSendWearScreenshotUseCase
import com.sza.fastmediasorter.wear.domain.usecase.DrainPendingVoiceNotesUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ImportNetworkSourcesUseCase
import com.sza.fastmediasorter.wear.domain.usecase.StoreTransferredStreamUseCase
import com.sza.fastmediasorter.wear.service.helpers.ListenRequestNotifier
import com.sza.fastmediasorter.wear.service.helpers.ListenSessionTerminator
import com.sza.fastmediasorter.wear.service.helpers.ScheduledMessageReceiver
import com.sza.fastmediasorter.wear.util.errorUnlessCancellation
import com.sza.fastmediasorter.wear.util.rethrowIfCancellation
import com.sza.fastmediasorter.wear.util.warnUnlessCancellation
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import javax.inject.Inject

/** Used when the phone opened the channel without a trailing name segment. */
private const val DEFAULT_INCOMING_FILE_NAME = "transferred_media"

@AndroidEntryPoint
class WatchWearListenerService : WearableListenerService() {

    private val envelopeCodec = WearEventEnvelopeCodec()

    // S4941: the platform injects this service on the main thread while start-up work builds the same
    // singletons off it, and the main thread then waited on their locks. Dependencies are therefore Lazy,
    // first resolved inside a callback, which the platform delivers on a background thread.
    @Inject lateinit var lazyImportNetworkSourcesUseCase: dagger.Lazy<ImportNetworkSourcesUseCase>

    private val importNetworkSourcesUseCase: ImportNetworkSourcesUseCase
        get() = lazyImportNetworkSourcesUseCase.get()

    // S2461: Lazy for S2626's reason - this service is constructed for every Data Layer message, and
    // only a settings push needs the apply-and-report chain behind the responder.
    @Inject lateinit var settingsPushResponder: dagger.Lazy<SettingsPushResponder>

    @Inject lateinit var lazyWearFileReceiverRepository: dagger.Lazy<WearFileReceiverRepository>

    private val wearFileReceiverRepository: WearFileReceiverRepository
        get() = lazyWearFileReceiverRepository.get()

    @Inject lateinit var lazyStoreTransferredStreamUseCase: dagger.Lazy<StoreTransferredStreamUseCase>

    private val storeTransferredStreamUseCase: StoreTransferredStreamUseCase
        get() = lazyStoreTransferredStreamUseCase.get()

    @Inject lateinit var lazyDrainPendingVoiceNotesUseCase: dagger.Lazy<DrainPendingVoiceNotesUseCase>

    private val drainPendingVoiceNotesUseCase: DrainPendingVoiceNotesUseCase
        get() = lazyDrainPendingVoiceNotesUseCase.get()

    @Inject lateinit var lazyPhoneCompanionRepository: dagger.Lazy<PhoneCompanionRepository>

    private val phoneCompanionRepository: PhoneCompanionRepository
        get() = lazyPhoneCompanionRepository.get()

    // S2431: what an arrived file or stream should be answered with. This service only dispatches the
    // event and puts the answer on the wire.
    @Inject lateinit var lazyTransferOutcomeCoordinator: dagger.Lazy<WearTransferOutcomeCoordinator>

    private val transferOutcomeCoordinator: WearTransferOutcomeCoordinator
        get() = lazyTransferOutcomeCoordinator.get()

    @Inject lateinit var lazyUploadOutcomeNotifier: dagger.Lazy<WearUploadOutcomeNotifier>

    private val uploadOutcomeNotifier: WearUploadOutcomeNotifier
        get() = lazyUploadOutcomeNotifier.get()

    @Inject lateinit var lazyGson: dagger.Lazy<Gson>

    private val gson: Gson
        get() = lazyGson.get()

    // S2550: the listening half. The notifier is the ONLY one of these that the start path touches -
    // ADR-6 puts the microphone behind the owner's tap, so nothing here reaches the capture service.
    @Inject lateinit var lazyListenRequestNotifier: dagger.Lazy<ListenRequestNotifier>

    private val listenRequestNotifier: ListenRequestNotifier
        get() = lazyListenRequestNotifier.get()

    @Inject lateinit var lazyListenRequestRegistry: dagger.Lazy<ListenRequestRegistry>

    private val listenRequestRegistry: ListenRequestRegistry
        get() = lazyListenRequestRegistry.get()

    @Inject lateinit var lazyListenAckSender: dagger.Lazy<ListenAckSender>

    private val listenAckSender: ListenAckSender
        get() = lazyListenAckSender.get()

    @Inject lateinit var lazyListenSessionTerminator: dagger.Lazy<ListenSessionTerminator>

    private val listenSessionTerminator: ListenSessionTerminator
        get() = lazyListenSessionTerminator.get()

    // S3216: the signal itself belongs to the SOS screen, so this service only relays the phone's two
    // commands to it - the bus is the only thing a service and a composable can both reach.
    @Inject lateinit var lazySosSyncBus: dagger.Lazy<SosSyncBus>

    private val sosSyncBus: SosSyncBus
        get() = lazySosSyncBus.get()

    // S4029: the listener is declared in both editions now, so a command whose screen an edition
    // withholds is refused here as well - a hidden route does not stop a Data Layer message.
    @Inject lateinit var capabilities: WearRestrictedCapabilities

    @Inject lateinit var lazyListenSessionStateHolder: dagger.Lazy<ListenSessionStateHolder>

    private val listenSessionStateHolder: ListenSessionStateHolder
        get() = lazyListenSessionStateHolder.get()

    @Inject lateinit var lazyListenPayloadCodec: dagger.Lazy<ListenSessionPayloadCodec>

    private val listenPayloadCodec: ListenSessionPayloadCodec
        get() = lazyListenPayloadCodec.get()

    // S2551: the camera-viewing half, which runs the other way - this watch asks and the phone
    // answers, so only the answer arrives here and there is no request to notify anyone about.
    @Inject lateinit var lazyCameraPayloadCodec: dagger.Lazy<CameraSessionPayloadCodec>

    private val cameraPayloadCodec: CameraSessionPayloadCodec
        get() = lazyCameraPayloadCodec.get()

    @Inject lateinit var lazyPhoneCameraSessionHolder: dagger.Lazy<PhoneCameraSessionHolder>

    private val phoneCameraSessionHolder: PhoneCameraSessionHolder
        get() = lazyPhoneCameraSessionHolder.get()

    // S2149: the phone's pins and stars; the apply withdraws only what the phone itself had sent.
    @Inject lateinit var applyPhoneStreamMarks: dagger.Lazy<ApplyPhoneStreamMarksUseCase>

    // S2142: the phone's «Send to..» list. Its own store rather than a watch setting - it is a
    // derivative of the owner's settings, and the settings mirrors are gated on parity of six files.
    @Inject lateinit var lazyWearSendToReceiversRepository: dagger.Lazy<WearSendToReceiversRepository>

    private val wearSendToReceiversRepository: WearSendToReceiversRepository
        get() = lazyWearSendToReceiversRepository.get()

    // S2531: the cast replies land here rather than on a listener the repository registers, because the
    // phone pushes session state between requests and two receivers would race over the same two paths.
    @Inject lateinit var lazyWearCastRepository: dagger.Lazy<WearCastRepository>

    private val wearCastRepository: WearCastRepository
        get() = lazyWearCastRepository.get()

    // S3109: the phone's text clipboard. Its own receiver rather than a branch body here, because the
    // write, the toast and the answer all have to outlive this service's callback.
    @Inject lateinit var lazyWearClipboardTextReceiver: dagger.Lazy<WearClipboardTextReceiver>

    private val wearClipboardTextReceiver: WearClipboardTextReceiver
        get() = lazyWearClipboardTextReceiver.get()

    @Inject lateinit var lazyCaptureAndSendWearScreenshotUseCase: dagger.Lazy<CaptureAndSendWearScreenshotUseCase>

    private val captureAndSendWearScreenshotUseCase: CaptureAndSendWearScreenshotUseCase
        get() = lazyCaptureAndSendWearScreenshotUseCase.get()

    // S3557: Lazy for S2626's reason - only a clock-style packet needs the store and the face refresh.
    @Inject lateinit var clockStyleReceiver: dagger.Lazy<WearClockStyleReceiver>

    // S3558: Lazy for the same reason - only a face-slots packet needs the store and the refresh.
    @Inject lateinit var faceSlotsReceiver: dagger.Lazy<WearFaceSlotsReceiver>

    // S3764: Lazy for S2626's reason - only a phone battery packet needs the store and the refresh.
    @Inject lateinit var phoneBatteryReceiver: dagger.Lazy<PhoneBatteryReportReceiver>

    // FMSAND-5665: Lazy for S2626's reason - only a saved-spot set needs the store and the merge.
    @Inject lateinit var touristSpotsReceiver: dagger.Lazy<WearTouristSpotsReceiver>

    // FMSAND-5668: Lazy for S2626's reason - only a tile config packet needs the store and mapping.
    @Inject lateinit var touristTilesReceiver: dagger.Lazy<WearTouristTilesReceiver>

    // S5265: Lazy for S2626's reason - only an on-demand watch battery request needs the sender.
    @Inject lateinit var watchBatteryReportSender: dagger.Lazy<WatchBatteryReportSender>

    // S4158: Lazy for S2626's reason - only a hand-over needs the encrypted store and the TLS client.
    @Inject lateinit var exchangeHandoverReceiver: dagger.Lazy<WearExchangeHandoverReceiver>

    // S4228: Lazy for S2626's reason - only a resource pass needs the encrypted PIN store.
    @Inject lateinit var resourcePassReceiver: dagger.Lazy<WearResourcePassReceiver>

    // S4248: Lazy for S2626's reason - only a scheduled message needs the notifier and the picture cache.
    @Inject lateinit var scheduledMessageReceiver: dagger.Lazy<ScheduledMessageReceiver>

    // Lazy for S2626's reason - only a question about the watch's files needs the media library.
    @Inject lateinit var watchFilesRequestHandler: dagger.Lazy<WatchFilesRequestHandler>

    // S2915: every handler below launches on the application-owned scope. The platform destroys this
    // service shortly after the callback returns, and the service-owned scope this used to cancel in
    // onDestroy took every job still in flight with it - a cancelled job reports nothing, so a slow
    // import, file transfer or DataStore write died without a log line on either device. The injected
    // scope is never cancelled by anything shorter-lived than the process.
    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    /**
     * S1862: the phone coming back into reach is what releases the notes taken while it was gone.
     *
     * This service is the alarm clock rather than a screen because the platform starts it by itself:
     * a drain wired to the recorder screen would only run while the user is already looking at the
     * list, which is exactly when the note is not forgotten. An empty node set is the phone leaving,
     * and there is nothing to do then - the notes are already pending.
     */
    override fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
        if (capabilityInfo.name != PHONE_COMPANION_CAPABILITY) return
        // S4011: the home rows follow this capability too. The repository re-runs its own node
        // lookup, because an empty set here cannot tell an uninstalled app from a phone out of range.
        phoneCompanionRepository.refresh()
        val phoneIsBack = capabilityInfo.nodes.isNotEmpty()
        if (phoneIsBack) {
            applicationScope.launch {
                drainPendingVoiceNotesUseCase()
            }
        }
    }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path.startsWith(WearDataLayerPaths.FILE_TRANSFER)) {
            val fileName = channel.path.substringAfterLast('/', DEFAULT_INCOMING_FILE_NAME)
            applicationScope.launch {
                val result = wearFileReceiverRepository.receiveFile(channel, fileName)
                Timber.i("Incoming file %s ended as %s", fileName, result.outcome)
                answerFileTransfer(channel.nodeId, result)
            }
        }
    }

    /**
     * S1884: tells the phone what became of the file it sent, when it asked to be told.
     *
     * A blank request id is the shipped S1861 sorting transfer, which was written before this path
     * existed and waits for nothing - answering it would put a message on the wire that no one reads.
     */
    private suspend fun answerFileTransfer(nodeId: String, result: WearFileReceiveResult) {
        val declaration = result.declaration ?: return
        if (declaration.requestId.isBlank()) return

        val outcome = transferOutcomeCoordinator.fileOutcome(result, declaration)
        sendFileTransferAck(nodeId, WearFileTransferAck(declaration.requestId, outcome))
    }

    private suspend fun sendFileTransferAck(nodeId: String, ack: WearFileTransferAck) {
        if (nodeId.isBlank()) return
        try {
            Wearable.getMessageClient(this)
                .sendMessage(
                    nodeId,
                    WearDataLayerPaths.FILE_TRANSFER_ACK,
                    gson.toJson(ack).toByteArray(Charsets.UTF_8)
                )
                .await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Failed to send file transfer ack")
        }
    }

    override fun onDataChanged(events: DataEventBuffer) {
        for (event in events) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
            val payloadBytes = dataMap.getByteArray("payload") ?: continue
            dispatchDataItem(event.dataItem.uri, payloadBytes)
        }
        events.release()
    }

    /**
     * Split out of [onDataChanged] because the loop plus one branch per path reached detekt's
     * complexity ceiling when S2142 added the fifth path. The payload is read once above rather than
     * per branch: every path carries it under the same key, and a data item without one is nothing
     * any branch could act on.
     */
    private fun dispatchDataItem(uri: android.net.Uri, payloadBytes: ByteArray) {
        when (uri.path) {
            WearDataLayerPaths.NETWORK_SOURCES_PUSH -> handlePush(payloadBytes, uri.host ?: "")
            WearDataLayerPaths.SETTINGS_PUSH -> handleSettingsPush(payloadBytes)
            WearDataLayerPaths.FILE_UPLOAD_OUTCOME -> handleFileUploadOutcome(payloadBytes, uri)
            WearDataLayerPaths.STREAM_PINS -> handleStreamPinsPush(payloadBytes)
            WearDataLayerPaths.SEND_TO_RECEIVERS -> handleSendToReceiversPush(payloadBytes)
            WearDataLayerPaths.CLOCK_STYLE -> handleClockStyle(payloadBytes)
            WearDataLayerPaths.FACE_SLOTS -> handleFaceSlots(payloadBytes)
            WearDataLayerPaths.PHONE_BATTERY -> handlePhoneBattery(payloadBytes)
            WearDataLayerPaths.TOURIST_SPOTS_FROM_PHONE -> applicationScope.launch {
                touristSpotsReceiver.get().handle(payloadBytes)
            }
            WearDataLayerPaths.TOURIST_TILES_FROM_PHONE -> applicationScope.launch {
                touristTilesReceiver.get().handle(payloadBytes)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun handleFileUploadOutcome(payloadBytes: ByteArray, uri: android.net.Uri) {
        applicationScope.launch {
            try {
                val outcome = gson.fromJson(
                    payloadBytes.decodeToString(),
                    com.sza.fastmediasorter.wear.domain.model.WearFileUploadOutcome::class.java
                )
                Timber.i(
                    "WearFileUploadOutcome received: %s, succeeded=%b, dest=%s",
                    outcome.fileName,
                    outcome.succeeded,
                    outcome.destination
                )
                if (!outcome.succeeded) {
                    uploadOutcomeNotifier.notifyUploadFailed(outcome.fileName, outcome.destination)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Failed to process WearFileUploadOutcome")
            } finally {
                runCatching {
                    Wearable.getDataClient(this@WatchWearListenerService).deleteDataItems(uri).await()
                }.onFailure { it.warnUnlessCancellation("Failed to delete consumed WearFileUploadOutcome data item") }
            }
        }
    }

    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            WearDataLayerPaths.PLAYBACK_CMD -> handlePlaybackCommand(event.data)
            WearDataLayerPaths.STREAM_TRANSFER ->
                handleStreamTransfer(event.sourceNodeId, event.data)
            WearDataLayerPaths.FILE_TRANSFER_META -> handleFileTransferMeta(event.data)
            WearDataLayerPaths.LISTEN_START -> handleListenStart(event.sourceNodeId, event.data)
            WearDataLayerPaths.LISTEN_STOP -> handleListenStop(event.sourceNodeId, event.data)
            WearDataLayerPaths.CAMERA_VIEW_ACK -> handleCameraViewAck(event.data)
            WearDataLayerPaths.CAST_ACK -> wearCastRepository.onAckReceived(event.data)
            WearDataLayerPaths.CAST_STATE -> wearCastRepository.onStateReceived(event.data)
            WearDataLayerPaths.CLIPBOARD_TEXT_FROM_PHONE ->
                handleClipboardText(event.sourceNodeId, event.data)
            WearDataLayerPaths.SCREENSHOT_REQUEST ->
                handleScreenshotRequest(event.sourceNodeId, event.data)
            else -> onSosMessageReceived(event)
        }
    }

    /**
     * S3216: the phone's two distress-signal commands, and since S4158 the exchange hand-over.
     *
     * Split off rather than added to the dispatch above, which is already at detekt's complexity
     * ceiling, and it is also where an unrecognised route now ends - the log line that used to sit on
     * the `else` moved here with it.
     *
     * Neither command touches the siren directly. The signal belongs to the screen, so a start becomes
     * a pending mode plus a launch and a stop becomes an event; [SosSyncBus] records why.
     */
    private fun onSosMessageReceived(event: MessageEvent) {
        when (event.path) {
            WearDataLayerPaths.SOS_START_FROM_PHONE -> startSosFromPhone(event.data)

            WearDataLayerPaths.SOS_STOP_FROM_PHONE -> {
                Timber.i("SOS: the phone asks this watch to stop signalling")
                sosSyncBus.requestStop()
            }

            // S4158 + FMSAND-6069: joins this tail because the dispatch above sits at detekt's complexity ceiling;
            // launched inline, as the receiver is what a handler function would delegate to anyway.
            WearDataLayerPaths.EXCHANGE_HANDOVER,
            WearDataLayerPaths.EXCHANGE_CIRCLE_JOIN ->
                applicationScope.launch {
                    exchangeHandoverReceiver.get().handleMessage(event.sourceNodeId, event.path, event.data)
                }

            // S4228: the PIN of a protected exchange folder, launched inline for the hand-over's reason above.
            WearDataLayerPaths.RESOURCE_PASS ->
                applicationScope.launch { resourcePassReceiver.get().handle(event.sourceNodeId, event.data) }

            // S4261: a broadcast with its descriptor and pass; joins this tail for the hand-over's reason above.
            WearDataLayerPaths.STREAM_BROADCAST_PASS -> handleStreamBroadcastPass(event.sourceNodeId, event.data)

            // S4248: a scheduled message from the phone; joins this tail for the hand-over's reason above.
            WearDataLayerPaths.SCHEDULED_MESSAGE ->
                applicationScope.launch { scheduledMessageReceiver.get().onMessage(event.sourceNodeId, event.data) }

            // S5265: phone opened battery dialog and asked for a fresh watch telemetry snapshot.
            WearDataLayerPaths.WATCH_BATTERY_REQUEST ->
                applicationScope.launch { watchBatteryReportSender.get().pushNow() }

            // The phone listing or fetching this watch's files; joins this tail for the hand-over's reason above.
            WearDataLayerPaths.WATCH_FILES_BROWSE_REQUEST,
            WearDataLayerPaths.WATCH_FILES_OPEN_REQUEST ->
                applicationScope.launch {
                    watchFilesRequestHandler.get().handle(event.sourceNodeId, event.path, event.data)
                }

            else -> Timber.d("WatchWearListenerService: unhandled message path ${event.path}")
        }
    }

    /**
     * S4029: refused before the bus is touched where the edition withholds the takeover programs. A
     * pending mode left on the bus would be picked up by any later SOS screen, and the launch would
     * only bounce off the launch-address check after the app had already come to the front.
     */
    private fun startSosFromPhone(data: ByteArray) {
        if (!capabilities.offersScreenTakeoverPrograms) {
            Timber.i("SOS: the phone asked this watch to signal; this edition does not offer it")
            return
        }
        val mode = SosMode.fromNameOrDefault(data.decodeToString().takeIf { it.isNotBlank() })
        Timber.i("SOS: the phone asks this watch to signal in mode %s", mode)
        sosSyncBus.requestStart(mode)
        startActivity(sosLaunchIntent())
    }

    /**
     * The app opened at the SOS destination, in the shape `MainActivity` already reads back (S2511).
     *
     * A launch target rather than a route string: a route is an address inside the navigation graph and
     * nothing outside the graph may name one, which is the whole reason `WearDestinationId` exists.
     */
    private fun sosLaunchIntent(): Intent =
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .also { intent -> WearLaunchTarget.Destination(WearDestinationId.SOS).writeTo(intent) }

    /**
     * The phone announcing a file before it opens the channel. Parsed on the caller's thread because
     * it is a few dozen bytes of JSON and the declaration must be in place before the channel event,
     * which GMS may deliver immediately afterwards.
     */
    private fun handleFileTransferMeta(data: ByteArray) {
        val metadata = try {
            gson.fromJson(data.decodeToString(), WearFileTransferMetadata::class.java)
        } catch (e: JsonSyntaxException) {
            // Nothing to correlate without a name, so the channel simply arrives undeclared and is
            // capped at the ceiling instead of at the declared size.
            Timber.w(e, "Failed to parse an incoming file declaration")
            null
        }
        if (metadata != null) {
            wearFileReceiverRepository.declare(metadata)
        }
    }

    /**
     * S2550 ADR-6: the whole watch-side start path, and it deliberately starts nothing.
     *
     * Strategic §6.1 measured both barriers that close the silent path - API 31 refuses a background
     * foreground-service start outside fourteen exemptions a Data Layer delivery matches nowhere, and
     * API 34 separately refuses to create a `microphone`-typed service from the background even when
     * the first has been waived. So this raises the request and returns; the microphone is opened from
     * the window the owner's tap opens, and from nowhere else.
     *
     * The two answers it does send are the two the owner will never see: a watch with notifications
     * off was never asked, and an unanswered request that timed out is not a request the phone should
     * still be waiting on.
     */
    private fun handleListenStart(nodeId: String, data: ByteArray) {
        val command = listenPayloadCodec.decodeCommand(data) ?: return
        if (isListenSessionTaken()) {
            // Refused rather than queued, and answered without touching the registry: the phone that
            // is already waiting must keep its claim on the one answer this watch has to give.
            listenAckSender.answerRefusalTo(nodeId, command.requestId, ListenRefusal.BUSY)
            return
        }
        listenRequestRegistry.remember(ListenRequester(nodeId, command.requestId))
        val posted = listenRequestNotifier.notifyListenRequest {
            listenAckSender.answerRefusal(ListenRefusal.EXPIRED)
        }
        if (!posted) {
            listenAckSender.answerRefusal(ListenRefusal.NOT_ASKED)
        }
    }

    /**
     * True while this watch owes an answer to somebody, or is already serving one.
     *
     * Both halves are needed and neither implies the other: a request may be posted with no session
     * yet, and a session may be live long after its notification was spent. Without the check a
     * second start would post a notification the confirmation path then declines to honour, because
     * the capture service ignores a start over an open session - the newcomer would wait on silence.
     */
    private fun isListenSessionTaken(): Boolean =
        listenRequestNotifier.hasPendingRequest || listenSessionStateHolder.state.value.isActive

    /**
     * S2551: the phone's answer to a camera command.
     *
     * Two answers are dropped rather than acted on. An undecodable payload comes from a phone on
     * another build, and the codec's null is how this process is left exactly as it was found rather
     * than crashing a service the system restarts. An ack naming another request answers a command
     * the owner already walked away from, and its address is a port that has since closed.
     *
     * S3223: the id of the LIVE session is matched too, not only the one being awaited. That is the
     * id the phone names when it announces the end of a session nobody here asked to end, and until
     * it was matched the announcement was dropped and the session ended only on a refused socket.
     */
    private fun handleCameraViewAck(data: ByteArray) {
        val ack = cameraPayloadCodec.decodeAck(data)
        val awaited = phoneCameraSessionHolder.awaitingRequestId
        val live = phoneCameraSessionHolder.liveRequestId
        when {
            ack == null -> Timber.w("Dropped an undecodable camera ack")

            ack.requestId != awaited && ack.requestId != live ->
                Timber.w("Dropped a camera ack for %s while awaiting %s", ack.requestId, awaited)

            ack.refusal != null -> phoneCameraSessionHolder.markRefused(
                ack.refusal.asSessionFailure(unrequested = ack.requestId != awaited)
            )

            else -> phoneCameraSessionHolder.markLive(
                PhoneCameraSessionState.Live(
                    requestId = ack.requestId,
                    url = ack.url,
                    lenses = ack.lenses,
                    activeLensId = ack.activeLensId
                )
            )
        }
    }

    /**
     * S3109: launched on the application scope, never on a service-owned one - the platform destroys
     * this service shortly after the callback returns, and S2915 recorded that a service-owned scope
     * took every job still in flight with it, so a slow handler died with no log line on either side.
     */
    private fun handleClipboardText(nodeId: String, data: ByteArray) {
        applicationScope.launch {
            wearClipboardTextReceiver.handle(nodeId, data)
        }
    }

    /**
     * S3110: the phone asking for a picture of this watch's screen.
     *
     * An unparseable request is answered too, under an empty request id: the phone has to be able to
     * tell a refusal from a lost link, and it can tolerate an id that matches nothing it sent.
     */
    private fun handleScreenshotRequest(nodeId: String, data: ByteArray) {
        applicationScope.launch {
            val ack = when (val parsed = WearScreenshotRequestCodec.parse(data, gson)) {
                is WearScreenshotRequestParseResult.Malformed -> WearScreenshotRequestAck(
                    requestId = "",
                    captured = false,
                    reason = WearScreenshotRefusalReasons.MALFORMED
                )

                is WearScreenshotRequestParseResult.UnsupportedVersion -> {
                    Timber.w("Screenshot request: unknown format version ${parsed.version}")
                    WearScreenshotRequestAck(
                        requestId = "",
                        captured = false,
                        reason = WearScreenshotRefusalReasons.UNSUPPORTED_VERSION
                    )
                }

                is WearScreenshotRequestParseResult.Parsed ->
                    captureAndSendWearScreenshotUseCase(parsed.payload.requestId)
            }
            sendScreenshotRequestAck(nodeId, ack)
        }
    }

    private suspend fun sendScreenshotRequestAck(nodeId: String, ack: WearScreenshotRequestAck) {
        if (nodeId.isBlank()) return
        try {
            Wearable.getMessageClient(this)
                .sendMessage(
                    nodeId,
                    WearDataLayerPaths.SCREENSHOT_REQUEST_ACK,
                    WearScreenshotRequestCodec.serializeAck(ack, gson)
                )
                .await()
        } catch (e: Exception) {
            e.errorUnlessCancellation("Failed to send screenshot request ack")
        }
    }

    /**
     * The stop half. Idempotent by construction: a stop with nothing running still answers, which is
     * what lets the phone send it without knowing what the watch has open.
     *
     * The requester is remembered again rather than reused, because a stop may arrive from a phone
     * that reconnected under a new node id since it asked to listen.
     */
    private fun handleListenStop(nodeId: String, data: ByteArray) {
        val command = listenPayloadCodec.decodeCommand(data) ?: return
        listenRequestRegistry.remember(ListenRequester(nodeId, command.requestId))
        listenSessionTerminator.end()
        listenAckSender.answerRefusal(ListenRefusal.STOPPED)
    }

    private fun handleStreamTransfer(nodeId: String, data: ByteArray) {
        applicationScope.launch {
            val payload = try {
                val envelope = envelopeCodec.decode(data)
                gson.fromJson(envelope.data.decodeToString(), WearStreamTransferPayload::class.java)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                // No parseable payload means no requestId either, so no ack can be correlated -
                // the phone reports the timeout outcome instead.
                Timber.e(e, "Failed to deserialize stream transfer payload")
                null
            } ?: return@launch
            val result = storeTransferredStreamUseCase(payload)
            if (result.ack.outcome != WearStreamTransferAck.OUTCOME_ERROR) {
                vibrateSuccess()
            }
            val ack = if (payload.openNow && result.channel != null) {
                transferOutcomeCoordinator.streamAck(result.channel, payload.requestId)
            } else {
                result.ack
            }
            sendStreamTransferAck(nodeId, ack)
        }
    }

    /**
     * S4261: the hand-off of a broadcast with its descriptor (LIVE-BROADCAST item P), answered on the same ack as
     * [handleStreamTransfer]. The payload may carry a password and `seal` keys, so a parse failure logs the exception
     * class and nothing of the bytes.
     */
    private fun handleStreamBroadcastPass(nodeId: String, data: ByteArray) {
        applicationScope.launch {
            val payload = try {
                val envelope = envelopeCodec.decode(data)
                gson.fromJson(envelope.data.decodeToString(), WearBroadcastHandoffPayload::class.java)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e("Failed to deserialize a broadcast hand-off - %s", e.javaClass.simpleName)
                null
            } ?: return@launch
            val result = storeTransferredStreamUseCase.storeBroadcast(payload)
            val outcome = result.ack.outcome
            if (outcome != WearStreamTransferAck.OUTCOME_ERROR && outcome != WearStreamTransferAck.OUTCOME_UNPLAYABLE) {
                vibrateSuccess()
            }
            val ack = if (payload.openNow && result.channel != null) {
                transferOutcomeCoordinator.streamAck(result.channel, payload.requestId)
            } else {
                result.ack
            }
            sendStreamTransferAck(nodeId, ack)
        }
    }

    private suspend fun sendStreamTransferAck(nodeId: String, ack: WearStreamTransferAck) {
        if (nodeId.isBlank()) return
        try {
            Wearable.getMessageClient(this)
                .sendMessage(
                    nodeId,
                    WearDataLayerPaths.STREAM_TRANSFER_ACK,
                    gson.toJson(ack).toByteArray(Charsets.UTF_8)
                )
                .await()
        } catch (e: Exception) {
            e.errorUnlessCancellation("Failed to send stream transfer ack")
        }
    }

    // S2461: handed over rather than launched here - the apply-and-report must outlive this service,
    // which the platform destroys shortly after the callback returns. The responder keeps its own
    // scope with a serialized exchange; S2915 moved the remaining handlers onto the application scope.
    private fun handleSettingsPush(payloadBytes: ByteArray) {
        settingsPushResponder.get().respond(payloadBytes, System.currentTimeMillis())
    }

    /**
     * S2149: stores the phone's pinned-stream set so the streams list can raise those channels.
     *
     * A payload that fails to parse is dropped rather than applied as an empty set: losing one bad
     * message must not silently clear a set the owner can only restore by re-pinning on the phone.
     */
    private fun handleStreamPinsPush(payloadBytes: ByteArray) {
        applicationScope.launch {
            try {
                val envelope = envelopeCodec.decode(payloadBytes)
                val payload = gson.fromJson(envelope.data.decodeToString(), WearStreamPinsPayload::class.java)
                applyPhoneStreamMarks.get()(payload)
            } catch (e: CancellationException) {
                // The service scope was torn down; swallowing this would leave the coroutine machinery
                // believing the job is still live (S1363/S1889/S1910).
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Failed to apply stream pins push - keeping the previously stored set")
            }
        }
    }

    /**
     * S2142: stores the «Send to..» receivers the phone offers, so the file menu can list them.
     *
     * A payload that fails to parse is dropped rather than applied as an empty list, the same rule
     * as [handleStreamPinsPush] and for the same reason: losing one bad message must not silently
     * clear a list the owner can only restore by toggling receivers again on the phone.
     */
    private fun handleSendToReceiversPush(payloadBytes: ByteArray) {
        applicationScope.launch {
            try {
                val envelope = envelopeCodec.decode(payloadBytes)
                val json = envelope.data.decodeToString()
                val payload = gson.fromJson(json, WearSendToReceiversPayload::class.java)
                wearSendToReceiversRepository.replaceAll(payload.receivers)
            } catch (e: CancellationException) {
                // The service scope was torn down; swallowing this would leave the coroutine
                // machinery believing the job is still live (S1363/S1889/S1910).
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Failed to apply send-to receivers push - keeping the stored list")
            }
        }
    }

    /** S3557: on the application scope for S2915's reason - the write outlives this callback. */
    private fun handleClockStyle(payloadBytes: ByteArray) {
        applicationScope.launch {
            clockStyleReceiver.get().handle(payloadBytes)
        }
    }

    /** S3558: on the application scope for S2915's reason - the write outlives this callback. */
    private fun handleFaceSlots(payloadBytes: ByteArray) {
        applicationScope.launch {
            faceSlotsReceiver.get().handle(payloadBytes)
        }
    }

    /** S3764: on the application scope for S2915's reason - the write outlives this callback. */
    private fun handlePhoneBattery(payloadBytes: ByteArray) {
        applicationScope.launch {
            phoneBatteryReceiver.get().handle(payloadBytes)
        }
    }

    private fun handlePlaybackCommand(data: ByteArray) {
        applicationScope.launch {
            try {
                val envelope = envelopeCodec.decode(data)
                val commandName = gson.fromJson(envelope.data.decodeToString(), String::class.java)
                val command = WearPlaybackCommand.valueOf(commandName)
                WatchPlaybackCommandEvents.commandFlow.emit(command)
            } catch (e: Exception) {
                e.errorUnlessCancellation("Failed to deserialize playback command")
            }
        }
    }

    private fun handlePush(payloadBytes: ByteArray, senderNodeId: String) {
        applicationScope.launch {
            try {
                val json = payloadBytes.decodeToString()
                val payload = gson.fromJson(json, WearSyncPayload::class.java)
                val result = importNetworkSourcesUseCase(payload)
                Timber.i("WatchWearListenerService: import done $result")
                vibrateSuccess()
                WatchSyncEvents.importResultFlow.emit(result)
                sendAck(senderNodeId, result)
            } catch (e: Exception) {
                e.errorUnlessCancellation("Failed to process sync payload")
                WatchSyncEvents.importErrorFlow.emit(e.message ?: "Unknown error")
            }
        }
    }

    private fun vibrateSuccess() {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService<VibratorManager>()?.defaultVibrator
        } else {
            getSystemService<Vibrator>()
        }
        vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 80, 60, 120), -1))
    }

    private suspend fun sendAck(nodeId: String, result: ImportResult) {
        if (nodeId.isBlank()) return
        val ackJson = gson.toJson(
            SyncAck(added = result.added, updated = result.updated, removed = result.removed)
        )
        try {
            Wearable.getMessageClient(this)
                .sendMessage(nodeId, WearDataLayerPaths.NETWORK_SOURCES_ACK, ackJson.toByteArray())
                .await()
        } catch (e: Exception) {
            e.errorUnlessCancellation("Failed to send ack to phone")
        }
    }
}

/**
 * S2278: the sync ack went out as a raw string template while the two transfer acks in this file
 * already used the injected [com.google.gson.Gson]. Nothing escaped the values, and a third
 * serialization idiom in one file is one the next reader has to notice.
 *
 * @param removed S2882: sources this watch deleted because the phone withdrew them. The phone reads
 *   these fields out of the JSON by name, so a phone that does not know this one simply scores it
 *   zero - the field is additive in both directions and needs no version handshake.
 */
private data class SyncAck(val added: Int, val updated: Int, val removed: Int)

/** Process-wide event bus for sync results on the watch. */
object WatchSyncEvents {
    val importResultFlow = MutableSharedFlow<ImportResult>(extraBufferCapacity = 1)
    val importErrorFlow = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val settingsErrorFlow = MutableSharedFlow<String>(extraBufferCapacity = 1)
}

/** Process-wide event bus for remote playback commands received from the phone. */
object WatchPlaybackCommandEvents {
    val commandFlow = MutableSharedFlow<WearPlaybackCommand>(extraBufferCapacity = 4)
}

/**
 * S1944: the phone asking the watch to open a channel, and the host saying it did.
 *
 * Same shape as [WatchPlaybackCommandEvents] and for the same reason: this service holds no reference
 * to the Activity or its navigation and cannot acquire one. The confirmation half exists because the
 * answer sent back to the phone depends on whether a screen was actually there to listen.
 */
object WatchStreamOpenEvents {
    val requestFlow = MutableSharedFlow<WearStreamChannel>(extraBufferCapacity = 4)
    val openedFlow = MutableSharedFlow<String>(extraBufferCapacity = 4)
}

/**
 * S1884: the phone asking the watch to show a file it just delivered, and the host saying it did.
 *
 * Deliberately the same pair as [WatchStreamOpenEvents] rather than a generalisation of it: the two
 * requests carry different payloads, and merging them would mean a screen collecting one kind of
 * open request also waking for the other. The echo is the landed path, which is unique per arrival
 * because the preview directory holds one file at a time.
 */
object WatchFileOpenEvents {
    val requestFlow = MutableSharedFlow<WearFileOpenRequest>(extraBufferCapacity = 4)
    val openedFlow = MutableSharedFlow<String>(extraBufferCapacity = 4)
}
