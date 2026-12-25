package com.sza.fastmediasorter.wear.data.wear

import android.content.Context
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.model.WEAR_FILE_TRANSFER_MAX_BYTES
import com.sza.fastmediasorter.wear.domain.model.WearWatchFilesItem
import com.sza.fastmediasorter.wear.domain.model.WearWatchFilesPage
import com.sza.fastmediasorter.wear.domain.model.WearWatchFilesRequest
import com.sza.fastmediasorter.wear.domain.model.WearWatchFilesStatus
import com.sza.fastmediasorter.wear.util.errorUnlessCancellation
import com.sza.fastmediasorter.wear.util.warnUnlessCancellation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/** A page well under the message ceiling of 100 KB even when every name has the longest length. */
internal const val WATCH_FILES_PAGE_SIZE = 50

/** A channel open waits for the phone app to be woken, the same window as every other channel here. */
private const val CHANNEL_TIMEOUT_MS = 30_000L

private const val STREAM_BUFFER_BYTES = 64 * 1024

/**
 * Serves the phone's two questions about the files on this watch: which files there are, and the bytes
 * of one of them.
 *
 * Every readable request gets an answer, a refusal included: the phone has to tell "the watch said no"
 * from "the watch is gone", because the user fixes the two in different places.
 */
class WatchFilesRequestHandler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
    private val source: WatchFilesSource,
    private val capabilities: WearRestrictedCapabilities
) {

    // The library, the files and the bridge fail in unrelated ways, and each of them has to end as an answer.
    @Suppress("TooGenericExceptionCaught")
    suspend fun handle(nodeId: String, path: String, data: ByteArray) {
        val request = parse(data) ?: return
        try {
            when {
                !capabilities.offersMediaAccess || !capabilities.offersContentTransfer ->
                    answer(nodeId, WearWatchFilesPage(request.requestId, WearWatchFilesStatus.MEDIA_ACCESS_MISSING))
                path == WearDataLayerPaths.WATCH_FILES_OPEN_REQUEST -> open(nodeId, request)
                else -> browse(nodeId, request)
            }
        } catch (e: Exception) {
            e.errorUnlessCancellation("The phone's question about the watch files could not be served")
            answer(nodeId, WearWatchFilesPage(request.requestId, WearWatchFilesStatus.FAILED))
        }
    }

    // A request with no readable id has nobody to answer: the phone correlates on the id alone.
    private fun parse(data: ByteArray): WearWatchFilesRequest? = try {
        gson.fromJson(data.decodeToString(), WearWatchFilesRequest::class.java)
    } catch (e: JsonSyntaxException) {
        Timber.w(e, "Unreadable watch files request")
        null
    }

    private suspend fun browse(nodeId: String, request: WearWatchFilesRequest) {
        val files = source.list()
        val page = watchFilesPage(request.requestId, files, request.offset ?: 0, source.hasMediaAccess())
        answer(nodeId, page)
        Timber.i("Watch files: answered %s, %d of %d", page.status, page.items.orEmpty().size, files.size)
    }

    private suspend fun open(nodeId: String, request: WearWatchFilesRequest) {
        val file = request.itemToken?.let { source.resolve(it) }
        // Measured rather than taken from the listing: MediaStore keeps the size of its last scan, and the
        // phone rejects a copy whose length differs from the one announced here.
        val length = file?.let { measure(it) }
        val status = when {
            file == null || length == null -> WearWatchFilesStatus.NOT_FOUND
            length > WEAR_FILE_TRANSFER_MAX_BYTES -> WearWatchFilesStatus.TOO_LARGE
            else -> WearWatchFilesStatus.OK
        }
        answer(nodeId, WearWatchFilesPage(request.requestId, status, sizeBytes = length))
        if (file != null && status == WearWatchFilesStatus.OK) {
            stream(nodeId, request.requestId, file)
        }
    }

    private suspend fun measure(file: WatchSharedFile): Long? = withContext(Dispatchers.IO) {
        try {
            context.contentResolver.openAssetFileDescriptor(file.uri, "r")?.use { it.length }
        } catch (e: IOException) {
            Timber.i(e, "A listed watch file is gone")
            null
        }
    }

    /**
     * A failure here is logged and not answered: the phone already holds an OK, and it reads a channel
     * that never opens or ends short as a failed transfer.
     */
    private suspend fun stream(nodeId: String, requestId: String, file: WatchSharedFile) {
        val channelClient = Wearable.getChannelClient(context)
        runCatching {
            val path = "${WearDataLayerPaths.WATCH_FILES_TRANSFER}/$requestId"
            val channel = withTimeoutOrNull(CHANNEL_TIMEOUT_MS) { channelClient.openChannel(nodeId, path).await() }
                ?: throw IOException("The phone did not take the channel in time")
            try {
                copyInto(channelClient, channel, file)
            } finally {
                closeChannel(channelClient, channel)
            }
        }.onFailure { it.warnUnlessCancellation("A watch file did not reach the phone") }
    }

    private suspend fun copyInto(
        channelClient: ChannelClient,
        channel: ChannelClient.Channel,
        file: WatchSharedFile
    ) = withContext(Dispatchers.IO) {
        channelClient.getOutputStream(channel).await().use { output ->
            val input = context.contentResolver.openInputStream(file.uri)
                ?: throw IOException("No stream behind a listed watch file")
            input.use { it.copyTo(output, STREAM_BUFFER_BYTES) }
            output.flush()
        }
    }

    private suspend fun closeChannel(channelClient: ChannelClient, channel: ChannelClient.Channel) {
        withContext(NonCancellable) {
            runCatching { channelClient.close(channel).await() }
                .onFailure { it.warnUnlessCancellation("Failed to close the watch file channel") }
        }
    }

    private suspend fun answer(nodeId: String, page: WearWatchFilesPage) {
        runCatching {
            Wearable.getMessageClient(context)
                .sendMessage(nodeId, WearDataLayerPaths.WATCH_FILES_PAGE, gson.toJson(page).toByteArray())
                .await()
        }.onFailure { it.warnUnlessCancellation("The watch files answer could not be sent") }
    }
}

/** Cuts one page out of [files]; an offset past the end is an empty last page, never an error. */
internal fun watchFilesPage(
    requestId: String,
    files: List<WatchSharedFile>,
    offset: Int,
    hasMediaAccess: Boolean
): WearWatchFilesPage {
    if (files.isEmpty() && !hasMediaAccess) {
        return WearWatchFilesPage(requestId, WearWatchFilesStatus.MEDIA_ACCESS_MISSING)
    }
    val start = offset.coerceIn(0, files.size)
    val rows = files.subList(start, minOf(start + WATCH_FILES_PAGE_SIZE, files.size))
    val end = start + rows.size
    return WearWatchFilesPage(
        requestId = requestId,
        status = WearWatchFilesStatus.OK,
        items = rows.map { file ->
            WearWatchFilesItem(
                token = file.token,
                name = file.name,
                mimeType = file.mimeType,
                sizeBytes = file.sizeBytes,
                modifiedAtMillis = file.modifiedAtMillis
            )
        },
        nextOffset = end.takeIf { it < files.size }
    )
}
