package com.sza.fastmediasorter.wear.util

import kotlinx.coroutines.CompletableDeferred
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * FMSAND-4490: a file that is read while it is still being written.
 *
 * The size of such a file on disk says nothing about where it ends, so the writer reports every step here and a
 * reader waits for the bytes it needs. Two kinds of reader wait: a player's loader thread, which may block and is
 * woken by an interrupt, and a coroutine, which must not block.
 *
 * The first outcome stands: a cancel that arrives after the last byte does not turn a whole file into a broken one.
 */
class GrowingFile(val file: File) {

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private val readable = CompletableDeferred<Unit>()
    private val ended = CompletableDeferred<Unit>()

    private var copied = 0L
    private var declaredLength: Long? = null
    private var whole = false
    private var brokenBy: IOException? = null

    /** Bytes written so far. */
    val copiedBytes: Long
        get() = lock.withLock { copied }

    /** Why the copy broke; null while it runs and after it ended whole. */
    val failure: IOException?
        get() = lock.withLock { brokenBy }

    /** The source answered. [lengthBytes] is its own word on the size, null when it gives none. */
    fun opened(lengthBytes: Long?) {
        lock.withLock {
            declaredLength = lengthBytes
            changed.signalAll()
        }
    }

    /** [count] more bytes are in the file. */
    fun append(count: Int) {
        lock.withLock {
            copied += count
            changed.signalAll()
        }
        readable.complete(Unit)
    }

    /**
     * The source reached its end. Fewer bytes than it declared is a broken copy and not a short file: a dropped
     * connection can look like an end, and a player would then stop the track early without a word.
     */
    @Throws(IOException::class)
    fun complete() {
        lock.withLock {
            val expected = declaredLength
            if (expected != null && copied < expected) {
                throw EOFException("The copy ended at $copied of $expected bytes")
            }
            if (brokenBy == null) whole = true
            changed.signalAll()
        }
        releaseWaitingCoroutines()
    }

    /** The copy ended before the file did; changes nothing once an outcome is known. */
    fun fail(cause: IOException) {
        lock.withLock {
            if (!whole && brokenBy == null) brokenBy = cause
            changed.signalAll()
        }
        releaseWaitingCoroutines()
    }

    /** Suspends until the first bytes are in; false when the copy broke before any arrived. */
    suspend fun awaitStart(): Boolean {
        readable.await()
        return copiedBytes > 0 || failure == null
    }

    /** Suspends until the copy ended; true when the file is whole. */
    suspend fun awaitEnd(): Boolean {
        ended.await()
        return failure == null
    }

    /**
     * Blocks until the full length is known: at once when the source declared it, otherwise when the copy ends.
     * A player that is told no length takes the item for a live one, so it is never told "unknown".
     */
    @Throws(IOException::class)
    fun awaitLength(): Long = waitFor { declaredLength ?: copied.takeIf { whole } }

    /**
     * Blocks until a byte at [position] can be read and answers how many are there from it on; 0 means the end.
     * Bytes that arrived before a break are still delivered, so the break is heard where the sound really stops.
     */
    @Throws(IOException::class)
    fun awaitAvailable(position: Long): Long = waitFor {
        val ready = copied - position
        when {
            ready > 0 -> ready
            whole -> 0L
            else -> null
        }
    }

    private inline fun waitFor(answer: () -> Long?): Long = lock.withLock {
        var ready = answer()
        while (ready == null) {
            // A fresh exception per reader: the stored one belongs to the copy, and its stack is the copy's.
            brokenBy?.let { throw IOException(it.message, it) }
            awaitChange()
            ready = answer()
        }
        ready
    }

    private fun awaitChange() {
        try {
            changed.await()
        } catch (e: InterruptedException) {
            throw InterruptedIOException("Interrupted while waiting for the copy").apply { initCause(e) }
        }
    }

    private fun releaseWaitingCoroutines() {
        readable.complete(Unit)
        ended.complete(Unit)
    }
}
