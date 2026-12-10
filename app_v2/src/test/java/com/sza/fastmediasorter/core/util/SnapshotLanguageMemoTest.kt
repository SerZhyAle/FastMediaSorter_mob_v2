package com.sza.fastmediasorter.core.util

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * S4512: the memo's three keys, proven on a private instance with a fake clock. The Robolectric
 * LocaleHelperExternalLocaleChangeTest cannot require a hit, because the process-global instance it
 * reaches is shared with the booted app's settings collectors.
 */
class SnapshotLanguageMemoTest {

    private var nowMs = START_MS
    private var reads = 0
    private var stored = LANGUAGE_RU
    private val memo = SnapshotLanguageMemo(TTL_MS) { nowMs }

    private fun read(snapshot: Any, revision: Int = 0): String = runBlocking {
        memo.getOrRead(snapshot, revision) {
            reads++
            stored
        }
    }

    @Test
    fun `callers of the same snapshot share one read`() {
        val snapshot = Any()

        assertEquals(LANGUAGE_RU, read(snapshot))
        stored = LANGUAGE_UK

        assertEquals(LANGUAGE_RU, read(snapshot))
        assertEquals(1, reads)
    }

    @Test
    fun `a new snapshot reads again`() {
        assertEquals(LANGUAGE_RU, read(Any()))
        stored = LANGUAGE_UK

        assertEquals(LANGUAGE_UK, read(Any()))
        assertEquals(2, reads)
    }

    @Test
    fun `a new revision reads again for the same snapshot`() {
        val snapshot = Any()

        assertEquals(LANGUAGE_RU, read(snapshot, revision = 0))
        stored = LANGUAGE_UK

        assertEquals(LANGUAGE_UK, read(snapshot, revision = 1))
    }

    @Test
    fun `the answer expires at the ttl`() {
        val snapshot = Any()

        assertEquals(LANGUAGE_RU, read(snapshot))
        stored = LANGUAGE_UK
        nowMs += TTL_MS - 1
        assertEquals(LANGUAGE_RU, read(snapshot))

        nowMs += 1

        assertEquals(LANGUAGE_UK, read(snapshot))
    }

    @Test
    fun `another snapshot takes the single slot`() {
        val snapshot = Any()

        read(snapshot)
        read(Any())

        read(snapshot)
        assertEquals(3, reads)
    }

    private companion object {
        const val LANGUAGE_RU = "ru"
        const val LANGUAGE_UK = "uk"
        const val TTL_MS = 1_000L
        const val START_MS = 100L
    }
}
