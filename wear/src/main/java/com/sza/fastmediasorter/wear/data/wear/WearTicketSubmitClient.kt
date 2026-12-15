package com.sza.fastmediasorter.wear.data.wear

import android.content.Context
import android.os.Build
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import com.google.gson.Gson
import com.sza.fastmediasorter.wear.BuildConfig
import com.sza.fastmediasorter.wear.core.logging.WearLogBuffer
import com.sza.fastmediasorter.wear.domain.model.WEAR_FILE_TRANSFER_MAX_BYTES
import com.sza.fastmediasorter.wear.util.rethrowIfCancellation
import com.sza.fastmediasorter.wear.util.warnUnlessCancellation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject

private const val NODE_LOOKUP_TIMEOUT_MS = 10_000L
private const val CHANNEL_OPEN_TIMEOUT_MS = 30_000L
private const val WEAR_TICKET_ACK_TIMEOUT_MS = 20_000L

/**
 * FMSAND-5642: sends a watch debug ticket (voice note + current [WearLogBuffer] snapshot) to the
 * paired phone over a single Data Layer ZIP channel and awaits its acknowledgement message.
 */
class WearTicketSubmitClient @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson
) {

    @Suppress("TooGenericExceptionCaught")
    suspend fun submit(
        voiceFile: File,
        voiceDurationMillis: Long
    ): WearTicketSubmitOutcome = withContext(Dispatchers.IO) {
        Timber.d("FMSAND-5642: watch submitting ticket durMs=%d", voiceDurationMillis)
        if (!voiceFile.isFile || voiceFile.length() <= 0L) {
            return@withContext WearTicketSubmitOutcome.VoiceMissing
        }
        if (voiceFile.length() > WEAR_FILE_TRANSFER_MAX_BYTES) {
            return@withContext WearTicketSubmitOutcome.TooLarge
        }

        val nodeId = firstConnectedNodeId()
            ?: return@withContext WearTicketSubmitOutcome.NoConnectedPhone

        val requestId = UUID.randomUUID().toString()
        val meta = WearTicketSubmitMeta(
            requestId = requestId,
            appVersionName = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE.toLong(),
            deviceModel = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE,
            capturedAtEpochMillis = System.currentTimeMillis(),
            voiceDurationMillis = voiceDurationMillis
        )
        val logText = WearLogBuffer.snapshot()

        val messageClient = Wearable.getMessageClient(context)
        val channelClient = Wearable.getChannelClient(context)
        val ack = CompletableDeferred<WearTicketSubmitAck>()
        val listener = ackListener(requestId, ack)

        try {
            messageClient.addListener(listener).await()
            val path = "${WearDataLayerPaths.WATCH_TICKET_SUBMIT}/$requestId"
            val channel = withTimeout(CHANNEL_OPEN_TIMEOUT_MS) {
                channelClient.openChannel(nodeId, path).await()
            }
            sendBundleOverChannel(channelClient, channel, meta, logText, voiceFile)

            val answer = withTimeoutOrNull(WEAR_TICKET_ACK_TIMEOUT_MS) { ack.await() }
            when {
                answer == null -> WearTicketSubmitOutcome.PhoneDidNotAnswer
                answer.accepted -> WearTicketSubmitOutcome.Delivered(answer.packetId)
                else -> WearTicketSubmitOutcome.PhoneRefused(answer.reason.orEmpty())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Watch ticket submission failed")
            WearTicketSubmitOutcome.Failed
        } finally {
            withContext(NonCancellable) {
                runCatching { messageClient.removeListener(listener).await() }
                    .onFailure { it.warnUnlessCancellation("Failed to remove ticket ack listener") }
            }
        }
    }

    private suspend fun sendBundleOverChannel(
        channelClient: ChannelClient,
        channel: ChannelClient.Channel,
        meta: WearTicketSubmitMeta,
        logText: String,
        voiceFile: File
    ) {
        try {
            channelClient.getOutputStream(channel).await().use { output ->
                WearTicketZipBuilder.writeBundle(output, meta, logText, voiceFile, gson)
                output.flush()
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { channelClient.close(channel).await() }
                    .onFailure { it.warnUnlessCancellation("Failed to close watch ticket channel") }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun firstConnectedNodeId(): String? = try {
        withTimeout(NODE_LOOKUP_TIMEOUT_MS) {
            Wearable.getNodeClient(context).connectedNodes.await().firstOrNull()?.id
        }
    } catch (e: Exception) {
        e.rethrowIfCancellation()
        Timber.w(e, "Watch ticket: connected node lookup failed")
        null
    }

    private fun ackListener(
        requestId: String,
        ack: CompletableDeferred<WearTicketSubmitAck>
    ) = MessageClient.OnMessageReceivedListener { event ->
        if (event.path == WearDataLayerPaths.WATCH_TICKET_ACK) {
            val received = runCatching {
                gson.fromJson(String(event.data, Charsets.UTF_8), WearTicketSubmitAck::class.java)
            }.getOrNull()
            val receivedId: String? = received?.requestId
            if (received != null && receivedId == requestId) {
                ack.complete(received)
            }
        }
    }
}
