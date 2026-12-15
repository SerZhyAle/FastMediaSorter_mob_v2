package com.sza.fastmediasorter.service

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.google.android.gms.wearable.ChannelClient
import com.google.gson.Gson
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.data.wear.WearTicketZipExtractResult
import com.sza.fastmediasorter.data.wear.WearTicketZipExtractor
import com.sza.fastmediasorter.domain.model.WearTicketSubmitAck
import com.sza.fastmediasorter.domain.model.WearTicketSubmitCodec
import com.sza.fastmediasorter.domain.model.WearTicketSubmitMeta
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketInboxRepository
import com.sza.fastmediasorter.domain.usecase.feedback.ObserveFeedbackFoldersUseCase
import com.sza.fastmediasorter.domain.usecase.ticket.ObserveTicketDriveAccountUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import javax.inject.Inject

/**
 * FMSAND-5642: receives a debug ticket ZIP bundle from the watch (`WATCH_TICKET_SUBMIT`), stages
 * it into [TicketInboxRepository] with `project = null` (PC triages from voice note, defaulting to
 * `fms_A`), answers on `WATCH_TICKET_ACK`, and triggers immediate delivery.
 */
class WearTicketSubmitReceiver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
    private val dataLayerRepository: WearableDataLayerRepository,
    private val ticketInboxRepository: TicketInboxRepository,
    private val observeFeedbackFolders: ObserveFeedbackFoldersUseCase,
    private val observeDriveAccount: ObserveTicketDriveAccountUseCase,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {

    @Suppress("TooGenericExceptionCaught")
    fun handleChannel(
        scope: CoroutineScope,
        channelClient: ChannelClient,
        channel: ChannelClient.Channel
    ) {
        val fallbackRequestId = channel.path.substringAfterLast('/', "").takeIf {
            it.isNotBlank() && channel.path.startsWith("${WearDataLayerPaths.WATCH_TICKET_SUBMIT}/")
        }.orEmpty()
        Timber.d("FMSAND-5642: phone received watch ticket channel path=%s", channel.path)
        scope.launch(ioDispatcher) {
            val tempDir = File(context.cacheDir, "$INCOMING_DIR/${UUID.randomUUID()}")
            try {
                val extracted = channelClient.getInputStream(channel).await().use { input ->
                    WearTicketZipExtractor.extract(input, tempDir, gson)
                }
                when (extracted) {
                    is WearTicketZipExtractResult.Invalid -> {
                        Timber.w("Wear ticket submit invalid: %s", extracted.reason)
                        answer(channel.nodeId, fallbackRequestId, accepted = false, reason = extracted.reason)
                    }
                    is WearTicketZipExtractResult.Extracted -> {
                        stageExtracted(scope, channel.nodeId, extracted)
                    }
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.w(e, "Wear ticket submit channel failed")
                answer(channel.nodeId, fallbackRequestId, accepted = false, reason = REASON_CHANNEL_FAILED)
            } finally {
                withContext(NonCancellable) {
                    runCatching { channelClient.close(channel).await() }
                        .onFailure { it.warnUnlessCancellation("Failed to close wear ticket channel") }
                    tempDir.deleteRecursively()
                }
            }
        }
    }

    private suspend fun stageExtracted(
        scope: CoroutineScope,
        nodeId: String,
        extracted: WearTicketZipExtractResult.Extracted
    ) {
        val meta = extracted.meta
        val stamp = FILE_STAMP_FORMAT.format(Instant.ofEpochMilli(meta.capturedAtEpochMillis))
        val destination = resolveDestination()
        val draft = TicketDraft(
            text = buildTicketText(meta),
            project = null,
            attachments = listOf(
                TicketAttachmentSource(
                    uri = Uri.fromFile(extracted.voiceFile).toString(),
                    displayName = "watch_voice_$stamp.m4a",
                    mimeType = MIME_AUDIO_MP4,
                    role = TicketAttachmentRole.VOICE,
                    sizeBytes = extracted.voiceFile.length()
                ),
                TicketAttachmentSource(
                    uri = Uri.fromFile(extracted.logFile).toString(),
                    displayName = "watch_log_$stamp.log",
                    mimeType = MIME_TEXT_PLAIN,
                    role = TicketAttachmentRole.LOG,
                    sizeBytes = extracted.logFile.length()
                )
            ),
            destination = destination,
            origin = TicketOrigin.TICKET
        )
        val staged = ticketInboxRepository.stage(draft)
        staged.fold(
            onSuccess = { packetId ->
                Timber.i("Wear ticket staged: %s -> %s", meta.requestId, packetId)
                answer(nodeId, meta.requestId, accepted = true, packetId = packetId)
                scope.launch(ioDispatcher) {
                    runCatching { ticketInboxRepository.deliverQueued() }
                        .onFailure { it.rethrowIfCancellation() }
                }
            },
            onFailure = { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Wear ticket staging failed")
                answer(nodeId, meta.requestId, accepted = false, reason = REASON_STAGE_FAILED)
            }
        )
    }

    /**
     * The folder choice waits on the exchange directory probe, which on a cold or idle phone can
     * outlast the watch's ack window; past [DESTINATION_RESOLVE_TIMEOUT_MS] the saved destination is
     * taken unvalidated (delivery reports a stale one), or Drive when nothing was saved.
     */
    private suspend fun resolveDestination(): TicketDestination {
        Timber.d("FMSAND-5664: phone resolving watch ticket destination with bounded wait")
        val startedAt = SystemClock.elapsedRealtime()
        val saved = ticketInboxRepository.lastDestination()
        val choice = withTimeoutOrNull(DESTINATION_RESOLVE_TIMEOUT_MS) { observeFeedbackFolders().first() }
        val destination = if (choice == null) {
            saved ?: TicketDestination.Drive
        } else {
            val driveAccount = observeDriveAccount().first()
            saved?.takeIf { isValidDestination(it, choice) } ?: defaultDestination(choice, driveAccount)
        }
        Timber.i(
            "Wear ticket destination %s in %d ms (folder choice %s)",
            destination.javaClass.simpleName,
            SystemClock.elapsedRealtime() - startedAt,
            if (choice == null) "timed out" else "resolved"
        )
        return destination
    }

    private fun isValidDestination(destination: TicketDestination, choice: FeedbackFolderChoice): Boolean =
        when (destination) {
            TicketDestination.Drive -> true
            TicketDestination.ExchangeDirect -> choice.directConfigured
            is TicketDestination.Folder -> choice.folders.any { it.resourceId == destination.resourceId }
        }

    private fun defaultDestination(choice: FeedbackFolderChoice, driveAccount: String?): TicketDestination {
        val directReadyOrSole =
            choice.directStatus is TicketDirectChannelStatus.Ready || choice.folders.isEmpty()
        return if (choice.directConfigured && driveAccount == null && directReadyOrSole) {
            TicketDestination.ExchangeDirect
        } else {
            TicketDestination.Drive
        }
    }

    private fun buildTicketText(meta: WearTicketSubmitMeta): String {
        val durationSec = (meta.voiceDurationMillis / MS_PER_SECOND).coerceAtLeast(1L)
        return buildString {
            appendLine("Watch ticket (default project: fms_A unless another project is spoken in voice note)")
            appendLine(
                "Watch: ${meta.deviceModel} (Android ${meta.androidRelease}), " +
                    "app ${meta.appVersionName} (${meta.appVersionCode})"
            )
            append("Voice note: ${durationSec}s. Watch log attached.")
        }
    }

    private suspend fun answer(
        nodeId: String,
        requestId: String,
        accepted: Boolean,
        packetId: String? = null,
        reason: String? = null
    ) {
        if (requestId.isBlank()) return
        val ack = WearTicketSubmitAck(
            requestId = requestId,
            accepted = accepted,
            packetId = packetId,
            reason = reason
        )
        runCatching {
            dataLayerRepository.sendMessage(
                nodeId,
                WearDataLayerPaths.WATCH_TICKET_ACK,
                WearTicketSubmitCodec.serializeAck(ack, gson)
            )
        }.onFailure { it.warnUnlessCancellation("Wear ticket submit ack failed") }
    }

    private companion object {
        const val INCOMING_DIR = "wear_ticket_incoming"
        const val MIME_AUDIO_MP4 = "audio/mp4"
        const val MIME_TEXT_PLAIN = "text/plain"
        const val REASON_CHANNEL_FAILED = "channel_failed"
        const val REASON_STAGE_FAILED = "stage_failed"
        const val MS_PER_SECOND = 1_000L
        const val DESTINATION_RESOLVE_TIMEOUT_MS = 6_000L

        val FILE_STAMP_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US).withZone(ZoneId.systemDefault())
    }
}
