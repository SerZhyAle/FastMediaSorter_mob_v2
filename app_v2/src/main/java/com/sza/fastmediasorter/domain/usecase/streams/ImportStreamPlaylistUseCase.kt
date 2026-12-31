package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.streams.catalog.M3uPlaylistParser
import com.sza.streams.catalog.M3uPlaylistParser.ParsedStreamEntry
import com.sza.streams.catalog.PlaylistDuplicateKey
import com.sza.streams.catalog.StreamMediaKindClassifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject

class ImportStreamPlaylistUseCase @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val parser: M3uPlaylistParser,
    private val classifier: StreamMediaKindClassifier,
    private val repository: StreamSourceRepository,
    private val statsSink: StatsSink,
) {
    /** [openFile] opens a picked file, with [listUrl] then naming it; without it the address is downloaded. */
    suspend operator fun invoke(
        listUrl: String,
        openFile: (() -> InputStream?)? = null,
    ): ImportResult = withContext(Dispatchers.IO) {
        val body = try {
            if (openFile == null) download(listUrl) else readFile(openFile)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Stream playlist import failed: download error for %s", listUrl)
            return@withContext ImportResult.Failure(e.message ?: "download error")
        }

        // USER-PLAYLIST 0.10 section 6 item A: the JSON carrier is optional and not read here, and the
        // M3U parser would take every non-comment JSON line for a stream URL, so it is refused whole.
        if (isJsonPlaylist(listUrl, body)) {
            Timber.w("Stream playlist import refused: JSON playlist carrier at %s", listUrl)
            return@withContext ImportResult.UnsupportedFormat
        }

        // USER-PLAYLIST rule 3: a file with an `#EXT-X-` line is a media manifest, not a list of channels.
        // The parser would return it as an empty list, which the user could not tell from a blank file.
        if (parser.isHlsManifest(body)) {
            Timber.w("Stream playlist import refused: HLS manifest at %s", listUrl)
            return@withContext ImportResult.HlsManifest
        }

        val parsed = try {
            parser.parse(body)
        } catch (e: Exception) {
            Timber.w(e, "Stream playlist import failed: parse error for %s", listUrl)
            return@withContext ImportResult.Failure(e.message ?: "parse error")
        }
        val entries = acceptedEntries(parsed)
        val skipped = parsed.size - entries.size
        val ignoredHeaders = parsed.sumOf { it.ignoredHeaderCount }
        if (ignoredHeaders > 0) {
            Timber.i("Stream playlist import: ignored %d invalid HTTP header directive(s)", ignoredHeaders)
        }

        // The parser takes any non-comment line for an address, so a file of any other kind comes back as
        // lines of which none can be launched. Only a list that declares itself one is merely empty.
        if (entries.isEmpty()) {
            val notAList = parsed.isNotEmpty() && !declaresPlaylist(body)
            return@withContext if (notAList) ImportResult.NotPlaylist else ImportResult.Empty
        }

        val now = System.currentTimeMillis()
        val sources = entries.map { entry ->
            StreamSourceEntity(
                id = UUID.randomUUID().toString(),
                url = entry.url,
                title = entry.title,
                mediaKind = classifier.classify(entry.url),
                sourceOrigin = "IMPORTED",
                sortIndex = 0,
                addedAt = now,
                // USER-PLAYLIST 0.15 section 12 item 1: group-title maps to category on new rows;
                // existing stored rows stay untouched because addAllIgnoringDuplicates never overwrites.
                category = entry.groupTitle,
            )
        }
        val inserted = repository.addAllIgnoringDuplicates(sources)
        // Counts the sources this import actually added (duplicates ignored), accumulated all-time.
        statsSink.record(StatsEvent.PlaylistImported(count = inserted.toLong()))
        ImportResult.Success(
            inserted = inserted,
            duplicate = sources.size - inserted,
            skipped = skipped,
            ignoredHeaders = ignoredHeaders,
        )
    }

    /**
     * STREAM-BANK 2.4 SB-A8 / SB-A11: the parser takes any non-comment line for a URL, so a line with an
     * unlaunchable scheme or no host is dropped here, and two spellings of one stream collapse to the
     * first. USER-PLAYLIST section 11 compares them by [PlaylistDuplicateKey] and keeps the address as
     * the file supplied it. Stored rows are never touched, the repository's insert-ignore keeps them.
     */
    private fun acceptedEntries(parsed: List<ParsedStreamEntry>): List<ParsedStreamEntry> {
        val valid = parsed.filter { classifier.isSupportedScheme(it.url) && hasHost(it.url) }
        val unique = valid.distinctBy { PlaylistDuplicateKey.of(it.url) }
        val dropped = parsed.size - unique.size
        if (dropped > 0) {
            Timber.i(
                "Stream playlist import: dropped %d of %d entries (%d invalid, %d duplicate)",
                dropped,
                parsed.size,
                parsed.size - valid.size,
                valid.size - unique.size
            )
        }
        return unique
    }

    private fun hasHost(url: String): Boolean {
        val authority = url.trim().substringAfter("://", "").takeWhile { it !in AUTHORITY_END }
        return authority.substringAfterLast('@').substringBefore(':').isNotBlank()
    }

    /**
     * The URL is user-typed, so it may be a large media file or a live stream that never reaches EOF.
     * The shared client has no call deadline, hence the derived one; the body is read under a byte cap,
     * and cancellation is checked per chunk because the blocking read does not observe it on its own.
     */
    private suspend fun download(listUrl: String): String {
        val request = Request.Builder().url(listUrl).build()
        val client = okHttpClient.newBuilder()
            .callTimeout(PLAYLIST_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val body = response.body ?: error("empty response body")
            describedMedia(response)?.let { error("the address serves media ($it), not a playlist") }
            // Re-wrapping keeps ResponseBody.string()'s charset and BOM handling for the capped bytes.
            return readCapped(body.byteStream()).toResponseBody(body.contentType()).string()
        }
    }

    private suspend fun readFile(openFile: () -> InputStream?): String {
        val stream = openFile() ?: error("the picked file cannot be opened")
        return stream.use { readCapped(it) }.toResponseBody().string()
    }

    private suspend fun readCapped(stream: InputStream): ByteArray {
        val buffer = ByteArray(READ_CHUNK_BYTES)
        val out = ByteArrayOutputStream()
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = stream.read(buffer)
            if (read == -1) break
            if (out.size() + read > MAX_PLAYLIST_BYTES) {
                error("playlist exceeds the ${MAX_PLAYLIST_BYTES / BYTES_PER_MIB} MiB cap")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * USER-PLAYLIST 0.11 section 8 item 3: the head alone shows a media stream - an Icecast/Shoutcast
     * station announces itself with `icy-` headers, or the type is in the audio or video family but not one of
     * the playlist types those families also register. Only positive evidence refuses: a missing or
     * generic type (`text/plain`, `application/octet-stream`) is common for real playlists on static
     * hosting, so it is read and left to the cap and the parser. Returns what the refusal names, or null.
     */
    private fun describedMedia(response: Response): String? {
        if (response.headers.names().any { it.startsWith(ICY_HEADER_PREFIX, ignoreCase = true) }) {
            return "a live stream"
        }
        val mediaType = response.body?.contentType()?.let { "${it.type}/${it.subtype}".lowercase() }
        return mediaType?.takeIf { type ->
            val isMediaFamily = type.startsWith("audio/") || type.startsWith("video/")
            isMediaFamily && PLAYLIST_TYPE_MARKERS.none { type.contains(it) }
        }
    }

    private fun declaresPlaylist(body: String): Boolean =
        body.lineSequence()
            .map { it.trimStart(BYTE_ORDER_MARK, ' ', '\t') }
            .any { line -> PLAYLIST_TAGS.any { line.startsWith(it, ignoreCase = true) } }

    private fun isJsonPlaylist(listUrl: String, body: String): Boolean {
        val path = listUrl.substringBefore('#').substringBefore('?')
        if (path.endsWith(JSON_EXTENSION, ignoreCase = true)) return true
        val firstChar = body.trimStart(BYTE_ORDER_MARK, ' ', '\t', '\r', '\n').firstOrNull()
        return firstChar == '{' || firstChar == '['
    }

    sealed interface ImportResult {
        /**
         * [duplicate] counts accepted addresses the catalog already held, [skipped] counts lines dropped
         * before the write: an invalid address, or a second spelling of one inside the same file, and
         * [ignoredHeaders] counts malformed `#EXTVLCOPT` header directives rejected without aborting import.
         */
        data class Success(
            val inserted: Int,
            val duplicate: Int = 0,
            val skipped: Int = 0,
            val ignoredHeaders: Int = 0,
        ) : ImportResult
        data object Empty : ImportResult
        data object NotPlaylist : ImportResult
        data object HlsManifest : ImportResult
        data object UnsupportedFormat : ImportResult
        data class Failure(val reason: String) : ImportResult
    }

    internal companion object {
        private const val BYTES_PER_MIB = 1024 * 1024
        private const val READ_CHUNK_BYTES = 8 * 1024
        private const val JSON_EXTENSION = ".json"
        private const val ICY_HEADER_PREFIX = "icy-"

        // mpegurl covers audio/x-mpegurl, audio/mpegurl and application/vnd.apple.mpegurl; scpls is PLS;
        // the x-ms-* trio are the Windows Media redirector lists a station link can also return.
        private val PLAYLIST_TYPE_MARKERS = listOf("mpegurl", "scpls", "x-ms-asf", "x-ms-wax", "x-ms-wvx")
        private const val BYTE_ORDER_MARK = '\uFEFF'
        private val PLAYLIST_TAGS = listOf("#EXTM3U", "#EXTINF")

        // STREAM-BANK 2.4 SB-A10 / USER-PLAYLIST 0.12 section 8 item 1: the reference reader's ceiling.
        // 16 MiB refused real 20 MiB IPTV lists; the cap still keeps a pasted media file off the heap.
        const val MAX_PLAYLIST_BYTES = 32 * BYTES_PER_MIB

        private val AUTHORITY_END = charArrayOf('/', '?', '#')

        // Finite on purpose: a host that trickles bytes resets the read timeout on every chunk.
        private const val PLAYLIST_CALL_TIMEOUT_SECONDS = 120L
    }
}
