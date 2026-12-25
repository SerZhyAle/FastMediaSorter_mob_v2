package com.sza.fastmediasorter.data.wear

import android.content.Context
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.domain.model.WatchFilesException
import com.sza.fastmediasorter.domain.model.WatchFilesFailure
import com.sza.fastmediasorter.domain.model.WearWatchFilesPage
import com.sza.fastmediasorter.domain.model.WearWatchFilesRequest
import com.sza.fastmediasorter.domain.model.WearWatchFilesStatus
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.service.WearDataLayerPaths
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import javax.inject.Inject

/** How long the watch gets to answer one question before its app counts as silent. */
private const val RESPONSE_TIMEOUT_MS = 10_000L

/** How long the watch gets to open the channel it has just agreed to. */
private const val TRANSFER_TIMEOUT_MS = 30_000L

private const val BUFFER_BYTES = 64 * 1024

/**
 * The phone half of the watch files protocol. Every call is one correlated round trip: a question out,
 * the one answer carrying its id back, and nothing that outlives the call. Whatever goes wrong leaves
 * as a [WatchFilesException] naming the reason.
 */
class WatchFilesClient @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val gson: Gson,
    private val dataLayerRepository: WearableDataLayerRepository
) {

    /** One page of the watch's files, starting after the first [offset] of them. */
    suspend fun page(offset: Int): WearWatchFilesPage = ask(
        WearDataLayerPaths.WATCH_FILES_BROWSE_REQUEST,
        WearWatchFilesRequest(requestId = UUID.randomUUID().toString(), offset = offset)
    )

    /**
     * Writes the bytes of the file listed under [token] into [destination]; a file that did not arrive
     * whole is deleted again.
     *
     * The wait for the channel is armed before the question leaves: the watch opens it right after its
     * answer, and a callback registered later is never told about a channel that is already open.
     */
    suspend fun fetch(token: String, destination: File, onBytes: suspend (Long, Long) -> Unit) {
        val request = WearWatchFilesRequest(requestId = UUID.randomUUID().toString(), itemToken = token)
        val channelClient = Wearable.getChannelClient(context)
        val opened = CompletableDeferred<ChannelClient.Channel>()
        val expectedPath = "${WearDataLayerPaths.WATCH_FILES_TRANSFER}/${request.requestId}"
        val callback = object : ChannelClient.ChannelCallback() {
            override fun onChannelOpened(channel: ChannelClient.Channel) {
                if (channel.path == expectedPath) opened.complete(channel)
            }
        }
        channelClient.registerChannelCallback(callback)
        try {
            val approval = ask(WearDataLayerPaths.WATCH_FILES_OPEN_REQUEST, request)
            val channel = withTimeoutOrNull(TRANSFER_TIMEOUT_MS) { opened.await() }
            val isWhole = channel != null &&
                receive(channelClient, channel, destination, approval.sizeBytes ?: UNKNOWN_SIZE, onBytes)
            if (!isWhole) throw WatchFilesException(WatchFilesFailure.FAILED)
        } finally {
            withContext(NonCancellable) {
                channelClient.unregisterChannelCallback(callback)
                // Also reached when the channel opened in the instant the wait for it expired; left open,
                // it would hold the sending watch until its own timeout.
                if (opened.isCompleted) closeChannel(channelClient, opened.await())
            }
        }
    }

    private suspend fun ask(path: String, request: WearWatchFilesRequest): WearWatchFilesPage {
        val nodeId = dataLayerRepository.getConnectedNodes().firstOrNull()?.id
        val page = nodeId?.let { roundTrip(it, path, request) }
        val failure = when {
            nodeId == null -> WatchFilesFailure.NOT_CONNECTED
            page == null -> WatchFilesFailure.NO_ANSWER
            else -> failureOf(page.status)
        }
        if (page == null || failure != null) {
            Timber.i("Watch files: %s ended as %s", path, failure)
            throw WatchFilesException(failure ?: WatchFilesFailure.NO_ANSWER)
        }
        return page
    }

    private suspend fun roundTrip(
        nodeId: String,
        path: String,
        request: WearWatchFilesRequest
    ): WearWatchFilesPage? {
        val messageClient = Wearable.getMessageClient(context)
        val answer = CompletableDeferred<WearWatchFilesPage>()
        val listener = MessageClient.OnMessageReceivedListener { event ->
            if (event.path == WearDataLayerPaths.WATCH_FILES_PAGE) {
                decode(event.data)?.takeIf { it.requestId == request.requestId }?.let { answer.complete(it) }
            }
        }
        return try {
            messageClient.addListener(listener).await()
            dataLayerRepository.sendMessage(nodeId, path, gson.toJson(request).toByteArray())
            withTimeoutOrNull(RESPONSE_TIMEOUT_MS) { answer.await() }
        } catch (e: ApiException) {
            // The watch went out of range between the node lookup and the send, or it holds no app to take it.
            Timber.i(e, "The watch did not take the question about its files")
            null
        } finally {
            withContext(NonCancellable) {
                runCatching { messageClient.removeListener(listener).await() }
                    .onFailure { it.warnUnlessCancellation("The watch files listener could not be removed") }
            }
        }
    }

    private fun decode(data: ByteArray): WearWatchFilesPage? = try {
        gson.fromJson(data.decodeToString(), WearWatchFilesPage::class.java)
    } catch (e: JsonSyntaxException) {
        Timber.w(e, "Unreadable watch files answer")
        null
    }

    /** Null means the watch agreed. A status this phone does not know arrives as null and is a failure. */
    private fun failureOf(status: WearWatchFilesStatus?): WatchFilesFailure? = when (status) {
        WearWatchFilesStatus.OK -> null
        WearWatchFilesStatus.MEDIA_ACCESS_MISSING -> WatchFilesFailure.MEDIA_ACCESS_MISSING
        WearWatchFilesStatus.NOT_FOUND -> WatchFilesFailure.NOT_FOUND
        WearWatchFilesStatus.TOO_LARGE -> WatchFilesFailure.TOO_LARGE
        WearWatchFilesStatus.FAILED, null -> WatchFilesFailure.FAILED
    }

    /** True once [destination] holds the whole file; on every other exit nothing is left at that path. */
    private suspend fun receive(
        channelClient: ChannelClient,
        channel: ChannelClient.Channel,
        destination: File,
        expectedBytes: Long,
        onBytes: suspend (Long, Long) -> Unit
    ): Boolean = withContext(ioDispatcher) {
        var isWhole = false
        try {
            val received = channelClient.getInputStream(channel).await().use { input ->
                copyTo(destination, input, expectedBytes, onBytes)
            }
            isWhole = expectedBytes < 0 || received == expectedBytes
            if (!isWhole) Timber.w("A watch file ended at %d of %d bytes", received, expectedBytes)
        } catch (e: IOException) {
            Timber.w(e, "The watch file transfer broke off")
        } catch (e: ApiException) {
            Timber.w(e, "The watch file channel could not be read")
        } finally {
            if (!isWhole) destination.delete()
        }
        isWhole
    }

    private suspend fun copyTo(
        destination: File,
        input: InputStream,
        expectedBytes: Long,
        onBytes: suspend (Long, Long) -> Unit
    ): Long = destination.outputStream().use { output ->
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        var read = input.read(buffer)
        while (read >= 0) {
            currentCoroutineContext().ensureActive()
            output.write(buffer, 0, read)
            total += read
            onBytes(total, expectedBytes.coerceAtLeast(0L))
            read = input.read(buffer)
        }
        total
    }

    private suspend fun closeChannel(channelClient: ChannelClient, channel: ChannelClient.Channel) {
        runCatching { channelClient.close(channel).await() }
            .onFailure { it.warnUnlessCancellation("The watch file channel could not be closed") }
    }

    private companion object {
        const val UNKNOWN_SIZE = -1L
    }
}
