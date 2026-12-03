package com.sza.fastmediasorter.ui.player.helpers

import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Paged text file reader using RandomAccessFile.
 * Reads text in configurable chunks (default 50KB) with page navigation.
 * Handles multi-byte character boundary correction at chunk edges.
 *
 * Page boundaries are aligned to newline characters where possible,
 * ensuring clean line breaks between pages.
 */
class TextFilePager(
    val file: File,
    var charset: Charset = Charsets.UTF_8,
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE
) : AutoCloseable {

    companion object {
        const val DEFAULT_CHUNK_SIZE = 50 * 1024 // 50KB
        const val MAX_FILE_SIZE = 100L * 1024 * 1024 // 100MB
        private const val NEWLINE_SEARCH_RANGE = 1024 // Search back up to 1KB for newline boundary
        private const val MAX_UTF8_CHAR_BYTES = 6 // Max backtrack for UTF-8 boundary
        private const val UTF16_UNIT_BYTES = 2L
        private const val HIGH_SURROGATE_FIRST_BYTE = 0xD8
        private const val HIGH_SURROGATE_LAST_BYTE = 0xDB
        private const val NEWLINE_BYTE = '\n'.code.toByte()
        private const val ZERO_BYTE: Byte = 0
    }

    private var raf: RandomAccessFile? = null
    private val rafLock = Any() // Shared lock for read/close synchronization

    @Volatile
    var fileSize: Long = file.length()
        private set

    // Lazily built index of byte offsets for each page start
    private val pageStartOffsets = mutableListOf<Long>()
    private var fullyIndexed = false

    // Line count per page (populated as pages are read)
    private val pageLineCounts = mutableMapOf<Int, Int>()

    // Pages holding bytes the charset could not decode; their text carries replacement characters.
    private val undecodablePages = mutableSetOf<Int>()

    private var contentRevision = 0

    /** Changes whenever the file is re-indexed, so offsets taken earlier are known to be stale. */
    val revision: Int
        get() = synchronized(rafLock) { contentRevision }

    private var activePage: Int = 0
    val currentPage: Int
        get() = synchronized(rafLock) { activePage }

    init {
        pageStartOffsets.add(0L)
    }

    fun open() {
        synchronized(rafLock) {
            raf = RandomAccessFile(file, "r")
            Timber.d("TextFilePager: opened ${file.name}, size=${fileSize}, charset=$charset, chunkSize=$chunkSize")
        }
    }

    internal fun replaceCachedContents(bytes: ByteArray) {
        synchronized(rafLock) {
            if (raf == null) return
            try {
                file.writeBytes(bytes)
            } finally {
                reindex()
            }
        }
    }

    /** Forget every offset after the file was rewritten. */
    fun reindex() {
        synchronized(rafLock) {
            fileSize = file.length()
            pageStartOffsets.clear()
            pageStartOffsets.add(0L)
            pageLineCounts.clear()
            undecodablePages.clear()
            fullyIndexed = false
            activePage = 0
            contentRevision++
        }
    }

    override fun close() {
        synchronized(rafLock) {
            try {
                raf?.close()
            } catch (e: IOException) {
                // EIO/other close failure means the backing fd or volume is already gone
                // (SD/USB unmount, dead content-provider fd). The descriptor is abandoned during
                // teardown either way - swallow so onDestroy is not crashed by a doomed close().
                Timber.w(e, "TextFilePager: close failed, fd already lost; abandoning")
            } finally {
                raf = null
            }
        }
        Timber.d("TextFilePager: closed")
    }

    /**
     * Read the page at the given index.
     * Pages are lazily indexed - reading page N will index all pages up to N.
     * Returns page text as String (may be empty for pages beyond EOF).
     */
    fun readPage(pageIndex: Int): String = synchronized(rafLock) {
        check(raf != null) { "TextFilePager not opened" }
        val text = loadPage(pageIndex)
        if (text != null) activePage = pageIndex
        text.orEmpty()
    }

    /** The page text without moving the active page; null past the last page or once closed. */
    fun peekPage(pageIndex: Int): String? = synchronized(rafLock) { loadPage(pageIndex) }

    /** [readPage] for a caller that may be overtaken by [close]: null instead of a failure. */
    fun readPageIfOpen(pageIndex: Int): String? = synchronized(rafLock) {
        loadPage(pageIndex)?.also { activePage = pageIndex }
    }

    fun hasDecodingErrors(pageIndex: Int): Boolean = synchronized(rafLock) { pageIndex in undecodablePages }

    /** Must be called under [rafLock]. */
    private fun loadPage(pageIndex: Int): String? {
        if (raf != null) ensureIndexedUpTo(pageIndex)
        return if (raf == null || pageIndex >= pageStartOffsets.size) {
            null
        } else {
            readIndexedPage(pageIndex)
        }
    }

    private fun readIndexedPage(pageIndex: Int): String {
        val startOffset = pageStartOffsets[pageIndex]

        // Determine end offset
        val endOffset: Long = when {
            pageIndex + 1 < pageStartOffsets.size -> pageStartOffsets[pageIndex + 1]
            fullyIndexed -> fileSize
            else -> {
                val end = findPageEnd(startOffset)
                if (end >= fileSize) {
                    fullyIndexed = true
                    fileSize
                } else {
                    pageStartOffsets.add(end)
                    end
                }
            }
        }

        val buffer = ByteArray((endOffset - startOffset).toInt().coerceAtLeast(0))
        raf?.let {
            it.seek(startOffset)
            it.readFully(buffer)
        }

        val text = decodePage(buffer, pageIndex)
        pageLineCounts[pageIndex] = text.count { it == '\n' } + if (text.isNotEmpty() && !text.endsWith('\n')) 1 else 0

        Timber.d("TextFilePager: page $pageIndex offset=$startOffset..$endOffset, ${text.length} chars")
        return text
    }

    private fun decodePage(bytes: ByteArray, pageIndex: Int): String = try {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = decoder.decode(ByteBuffer.wrap(bytes)).toString()
        undecodablePages.remove(pageIndex)
        text
    } catch (e: CharacterCodingException) {
        Timber.i(e, "TextFilePager: page $pageIndex has bytes $charset cannot decode")
        undecodablePages.add(pageIndex)
        String(bytes, charset)
    }

    /**
     * Get estimated total page count.
     * Accurate once [fullyIndexed], otherwise estimated from file size.
     */
    fun getEstimatedPageCount(): Int = synchronized(rafLock) {
        if (fullyIndexed) {
            pageStartOffsets.size
        } else {
            maxOf(pageStartOffsets.size, ((fileSize + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1))
        }
    }

    fun isFullyIndexed(): Boolean = synchronized(rafLock) { fullyIndexed }

    /**
     * Whether the file fits entirely in a single page (no paging needed).
     */
    fun isSinglePage(): Boolean = fileSize <= chunkSize

    fun hasNextPage(): Boolean = synchronized(rafLock) {
        if (!fullyIndexed && currentPage + 1 >= pageStartOffsets.size) {
            ensureIndexedUpTo(currentPage + 1)
        }
        if (fullyIndexed) currentPage + 1 < pageStartOffsets.size else true
    }

    fun hasPreviousPage(): Boolean = synchronized(rafLock) { currentPage > 0 }

    /**
     * Get the starting line number (1-based) for a given page.
     * A search may jump ahead, so a previous page not read yet is read here.
     */
    fun getStartLineNumber(pageIndex: Int): Int = synchronized(rafLock) {
        var lineNum = 1
        for (i in 0 until pageIndex) {
            if (i !in pageLineCounts) loadPage(i)
            lineNum += pageLineCounts[i] ?: 0
        }
        lineNum
    }

    // --- Private helpers ---

    /**
     * Lazily index pages up to the target page index.
     */
    private fun ensureIndexedUpTo(targetPageIndex: Int) {
        if (fullyIndexed) return

        while (pageStartOffsets.size <= targetPageIndex && !fullyIndexed) {
            val lastOffset = pageStartOffsets.last()
            val nextEnd = findPageEnd(lastOffset)
            if (nextEnd >= fileSize) {
                fullyIndexed = true
            } else {
                pageStartOffsets.add(nextEnd)
            }
        }
    }

    /**
     * Find the end offset for a page starting at [startOffset].
     * Tries to end at a newline boundary within [chunkSize] bytes.
     */
    private fun findPageEnd(startOffset: Long): Long {
        raf ?: throw IllegalStateException("TextFilePager not opened")

        val remaining = fileSize - startOffset
        if (remaining <= chunkSize) {
            return fileSize // Last page covers the rest
        }

        val tentativeEnd = startOffset + chunkSize

        // Search backward from tentativeEnd to find last newline
        val searchSize = minOf(NEWLINE_SEARCH_RANGE.toLong(), (tentativeEnd - startOffset)).toInt()
        val searchStart = tentativeEnd - searchSize
        val searchBuffer = ByteArray(searchSize)

        synchronized(rafLock) {
            val r = raf ?: return tentativeEnd
            r.seek(searchStart)
            r.readFully(searchBuffer)
        }

        // Find last newline in search buffer
        for (i in searchBuffer.size - 1 downTo 0) {
            if (endsLineBreak(searchBuffer, i, searchStart + i)) {
                val newlineOffset = searchStart + i + 1 // Next page starts after newline
                if (newlineOffset > startOffset) {
                    return newlineOffset
                }
            }
        }

        // No newline found - use charset boundary correction
        return adjustForCharsetBoundary(tentativeEnd)
    }

    private fun isUtf16(): Boolean = charset.name().startsWith("UTF-16", ignoreCase = true)

    private fun isLittleEndian(): Boolean = charset.name().endsWith("LE", ignoreCase = true)

    /** Whether the byte at [index] is the last byte of a line break; [offset] is its place in the file. */
    private fun endsLineBreak(buffer: ByteArray, index: Int, offset: Long): Boolean = when {
        !isUtf16() -> buffer[index] == NEWLINE_BYTE
        // A UTF-16 break is a two-byte unit starting on an even offset, so it ends on an odd one.
        index == 0 || offset % UTF16_UNIT_BYTES == 0L -> false
        isLittleEndian() -> buffer[index - 1] == NEWLINE_BYTE && buffer[index] == ZERO_BYTE
        else -> buffer[index - 1] == ZERO_BYTE && buffer[index] == NEWLINE_BYTE
    }

    /** Page ends must not split a code unit or a surrogate pair. */
    private fun alignToUtf16Character(offset: Long): Long = synchronized(rafLock) {
        val aligned = offset - offset % UTF16_UNIT_BYTES
        val r = raf
        if (r == null || aligned < UTF16_UNIT_BYTES) {
            aligned
        } else {
            r.seek(aligned - UTF16_UNIT_BYTES)
            val first = r.read()
            val second = r.read()
            val highByte = if (isLittleEndian()) second else first
            val splitsPair = highByte in HIGH_SURROGATE_FIRST_BYTE..HIGH_SURROGATE_LAST_BYTE
            if (splitsPair) aligned - UTF16_UNIT_BYTES else aligned
        }
    }

    /**
     * Adjust offset to avoid splitting multi-byte characters.
     * For UTF-8: back up to find a non-continuation byte (not 10xxxxxx).
     * For single-byte charsets (ISO-8859-1, Windows-*): no adjustment needed.
     */
    private fun adjustForCharsetBoundary(offset: Long): Long {
        if (isUtf16()) return alignToUtf16Character(offset)
        val charsetName = charset.name().lowercase()
        if (charsetName.startsWith("iso-8859") || charsetName.startsWith("windows-") ||
            charsetName == "us-ascii" || charsetName.startsWith("koi8")
        ) {
            return offset // Single-byte charset - safe at any boundary
        }

        // UTF-8 / multi-byte boundary correction
        raf ?: return offset
        var pos = offset

        synchronized(rafLock) {
            val r = raf ?: return offset
            while (pos > 0 && offset - pos < MAX_UTF8_CHAR_BYTES) {
                r.seek(pos)
                val b = r.read()
                if (b and 0xC0 != 0x80) {
                    // Not a continuation byte - safe boundary
                    return pos
                }
                pos--
            }
        }

        return offset
    }
}
