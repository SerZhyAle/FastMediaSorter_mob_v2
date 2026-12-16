package com.sza.fastmediasorter.wear.domain.usecase

import android.content.Context
import com.sza.fastmediasorter.wear.data.network.RemoteFileStream
import com.sza.fastmediasorter.wear.data.network.ftp.FtpDataSource
import com.sza.fastmediasorter.wear.data.network.sftp.SftpDataSource
import com.sza.fastmediasorter.wear.data.network.smb.SmbDataSource
import com.sza.fastmediasorter.wear.domain.model.NetworkSource
import com.sza.fastmediasorter.wear.domain.model.NetworkSourceType
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import com.sza.fastmediasorter.wear.util.GrowingFile
import com.sza.fastmediasorter.wear.util.MediaCacheEvictor
import com.sza.fastmediasorter.wear.util.NetworkUriParser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject

private const val BYTES_PER_MB = 1024L * 1024L
private const val AUDIO_CACHE_CAP_MB = 100L
private const val VIDEO_CACHE_CAP_MB = 300L
private const val IMAGE_CACHE_CAP_MB = 50L

// S2532: the smallest of the four media kinds. A document is fetched to be read as text under a far tighter
// in-memory cap, so anything the reader could ever show fits many times over inside this dir.
private const val DOCUMENT_CACHE_CAP_MB = 20L

// S3407: a fetched FileDO container is deleted the moment its credential attempt ends, so this cap
// only bounds what a killed process left behind. The copy being opened is never the one evicted.
private const val CONTAINER_CACHE_CAP_MB = 20L

/**
 * FMSAND-4490: the piece a played copy is read in. SMB asks the server for this much at once, so it is also how long
 * the first sound waits there: two seconds over the Bluetooth proxy, not the eight of the library's own megabyte.
 */
private const val COPY_BUFFER_BYTES = 256 * 1024

private val LEGACY_CACHE_DIR_NAMES = listOf("smb_audio", "smb_video", "smb_images")

/**
 * Downloads a browsed network file into a bounded cache dir and hands back the local copy.
 *
 * S1687: this is the single place that decides which protocol a network file is read over. Each of
 * the three player view models used to decide for itself and every one of them called SMB, so a file
 * browsed over FTP or SFTP listed correctly and then failed to open. Routing lives here, once,
 * because a decision duplicated three times is a decision that gets fixed in one of them.
 */
class DownloadNetworkFileUseCase @Inject constructor(
    private val networkSourceRepository: NetworkSourceRepository,
    private val smbDataSource: SmbDataSource,
    private val ftpDataSource: FtpDataSource,
    private val sftpDataSource: SftpDataSource,
    @ApplicationContext private val context: Context
) {

    /** Media kind being downloaded - fixes the cache dir and how much of it may be kept. */
    enum class Kind(val cacheDirName: String, val capBytes: Long) {
        AUDIO("net_audio", AUDIO_CACHE_CAP_MB * BYTES_PER_MB),
        VIDEO("net_video", VIDEO_CACHE_CAP_MB * BYTES_PER_MB),
        IMAGE("net_images", IMAGE_CACHE_CAP_MB * BYTES_PER_MB),
        DOCUMENT("net_documents", DOCUMENT_CACHE_CAP_MB * BYTES_PER_MB),

        /** Kept apart so fetching a container never evicts a file a player cached for reuse. */
        CONTAINER("net_containers", CONTAINER_CACHE_CAP_MB * BYTES_PER_MB)
    }

    suspend operator fun invoke(selected: SelectedMedia, kind: Kind): Result<File> =
        withContext(Dispatchers.IO) {
            val startedAt = System.nanoTime()
            resolveSource(selected.sourceId)
                .mapCatching { source -> openStream(source, selected.streamUri).getOrThrow() }
                .mapCatching { stream -> cacheStream(stream, selected, kind, openedAfterMs = sinceMs(startedAt)) }
                .onFailure { Timber.e(it, "Failed to download network file: ${selected.file.name}") }
        }

    /**
     * FMSAND-4490: copies a network track into [target] while a player already reads it, and reports there how the copy
     * ended. A cancel alone is left unreported: whoever cancels owns [target] and knows why.
     */
    suspend fun copyInto(selected: SelectedMedia, target: GrowingFile) {
        withContext(Dispatchers.IO) {
            val startedAt = System.nanoTime()
            val copied = resolveSource(selected.sourceId)
                .mapCatching { source -> openSizedStream(source, selected.streamUri).getOrThrow() }
                .mapCatching { stream -> copyStream(stream, selected, target, openedAfterMs = sinceMs(startedAt)) }
            // The result above holds a cancel like any failure, and a track left behind is not an error to report.
            ensureActive()
            copied.onFailure { e ->
                Timber.e(e, "Failed to copy network file: ${selected.file.name}")
                target.fail(e as? IOException ?: IOException(e))
            }
        }
    }

    private suspend fun copyStream(
        stream: RemoteFileStream,
        selected: SelectedMedia,
        target: GrowingFile,
        openedAfterMs: Long
    ) {
        purgeLegacyCacheDirs()
        val copyStartedAt = System.nanoTime()
        target.opened(stream.lengthBytes)
        coroutineScope {
            // A read blocked on a slow link never sees a cancel. Closing the stream from beside it does wake it, and
            // UNDISPATCHED is what makes that certain even for a copy cancelled before it got here.
            val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    runCatching { stream.close() }
                        .onFailure { Timber.w(it, "Failed to close the remote file of a copy") }
                }
            }
            try {
                writeChunks(stream, target)
                // Before the close: the bytes decide whether the file is whole, not the server's goodbye.
                target.complete()
            } finally {
                closer.cancel()
            }
        }
        Timber.d(
            "Network file cached: ${selected.file.name}, ${target.copiedBytes} bytes, " +
                "opened after $openedAfterMs ms, copied in ${sinceMs(copyStartedAt)} ms"
        )
        target.file.parentFile?.let { cacheDir ->
            MediaCacheEvictor.evictOldestUntilUnderCap(cacheDir, target.file, Kind.AUDIO.capBytes)
        }
    }

    private suspend fun writeChunks(stream: RemoteFileStream, target: GrowingFile) {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        FileOutputStream(target.file).use { output ->
            var count = stream.read(buffer)
            while (count >= 0) {
                currentCoroutineContext().ensureActive()
                output.write(buffer, 0, count)
                target.append(count)
                count = stream.read(buffer)
            }
        }
    }

    private fun sinceMs(startedAtNanos: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)

    private suspend fun resolveSource(sourceId: String?): Result<NetworkSource> {
        val source = sourceId?.let { networkSourceRepository.getSourceById(it) }
        return when {
            sourceId == null ->
                Result.failure(IllegalStateException("No network source recorded for this file"))
            source == null ->
                Result.failure(IllegalStateException("Network source is no longer configured"))
            else -> Result.success(source)
        }
    }

    private suspend fun openStream(source: NetworkSource, streamUri: String): Result<InputStream> {
        return when (source.type) {
            NetworkSourceType.SMB -> overSmbSession(source) { smbDataSource.getFileStream(streamUri) }
            NetworkSourceType.FTP -> ftpDataSource.getFileStream(source, NetworkUriParser.remotePathOf(streamUri))
            NetworkSourceType.SFTP -> sftpDataSource.getFileStream(source, NetworkUriParser.remotePathOf(streamUri))
        }
    }

    private suspend fun openSizedStream(source: NetworkSource, streamUri: String): Result<RemoteFileStream> {
        return when (source.type) {
            NetworkSourceType.SMB -> overSmbSession(source) { smbDataSource.getSizedFileStream(streamUri) }
            NetworkSourceType.FTP -> ftpDataSource.getSizedFileStream(source, NetworkUriParser.remotePathOf(streamUri))
            NetworkSourceType.SFTP ->
                sftpDataSource.getSizedFileStream(source, NetworkUriParser.remotePathOf(streamUri))
        }
    }

    /**
     * SMB holds one connected client for the whole session and its paths are share-relative, so the
     * browse screen's connect normally supplies the credentials. Reconnecting here covers the player
     * that outlived that connection, which is what the captured stack trace died on.
     */
    private suspend fun <T> overSmbSession(source: NetworkSource, open: suspend () -> Result<T>): Result<T> {
        val connected = if (smbDataSource.isConnected()) {
            Result.success(Unit)
        } else {
            smbDataSource.connect(source)
        }
        return connected.mapCatching { open().getOrThrow() }
    }

    /**
     * S4471: [openedAfterMs] is the time from the start of the call to the opened stream (route, session,
     * channel); the copy is timed here. Both go into the one log line, which is how the ten seconds a
     * watch spends on a short file get split before anybody decides what to change.
     */
    private fun cacheStream(stream: InputStream, selected: SelectedMedia, kind: Kind, openedAfterMs: Long): File {
        purgeLegacyCacheDirs()

        val cacheDir = File(context.cacheDir, kind.cacheDirName)
        cacheDir.mkdirs()
        val tempFile = File(cacheDir, "${selected.streamUri.hashCode()}_${selected.file.name}")

        val copyStartedAt = System.nanoTime()
        stream.use { input ->
            FileOutputStream(tempFile).use { output -> input.copyTo(output) }
        }
        Timber.d(
            "Network file cached: ${tempFile.name}, ${tempFile.length()} bytes, " +
                "opened after $openedAfterMs ms, copied in ${sinceMs(copyStartedAt)} ms"
        )

        MediaCacheEvictor.evictOldestUntilUnderCap(cacheDir, tempFile, kind.capBytes)
        return tempFile
    }

    /**
     * The per-protocol dirs replaced SMB-only ones. Without this the retired dirs stay on watch
     * storage for good, outside every cap, since nothing writes to them any more.
     */
    private fun purgeLegacyCacheDirs() {
        LEGACY_CACHE_DIR_NAMES
            .map { File(context.cacheDir, it) }
            .filter { it.exists() }
            .forEach { dir ->
                if (!dir.deleteRecursively()) {
                    Timber.w("Failed to delete legacy cache dir ${dir.name}")
                }
            }
    }
}
