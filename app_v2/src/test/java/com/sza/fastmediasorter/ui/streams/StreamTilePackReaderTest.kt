package com.sza.fastmediasorter.ui.streams

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * S1445: the container contract of [StreamTilePackReader] - entry name is the slot index as a plain
 * decimal string. That name is the one thing that can silently drift between the offline packer and
 * the app, so it is asserted against a real ZIP rather than a mock. Bitmap decoding itself is
 * Robolectric's, so these tests prove entry addressing, not image fidelity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamTilePackReaderTest {

    private val context = RuntimeEnvironment.getApplication()
    private val budget = StreamTilePackReader.budgetBytes(context)

    private fun packWithEntries(vararg indices: Int): File {
        val file = File(context.filesDir, "tiles-${indices.joinToString("-")}.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            indices.forEach { index ->
                zip.putNextEntry(ZipEntry(index.toString()))
                zip.write(byteArrayOf(0x52, 0x49, 0x46, 0x46))
                zip.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `absent pack reports no pack and yields no tile`() = runTest {
        val reader = StreamTilePackReader({ null }, budget)

        assertFalse(reader.hasPack())
        assertNull(reader.tile(0))
    }

    @Test
    fun `present pack reports a pack`() {
        val reader = StreamTilePackReader({ packWithEntries(0, 1, 2) }, budget)

        assertTrue(reader.hasPack())
    }

    @Test
    fun `entry is addressed by the plain decimal index`() = runTest {
        val reader = StreamTilePackReader({ packWithEntries(0, 1, 2) }, budget)
        try {
            assertNotNull("index 1 must resolve to the entry named 1", reader.tile(1))
        } finally {
            reader.close()
        }
    }

    @Test
    fun `index with no entry yields no tile`() = runTest {
        val reader = StreamTilePackReader({ packWithEntries(0, 1, 2) }, budget)
        try {
            assertNull(reader.tile(7))
        } finally {
            reader.close()
        }
    }

    @Test
    fun `negative index yields no tile`() = runTest {
        val reader = StreamTilePackReader({ packWithEntries(0) }, budget)
        try {
            assertNull(reader.tile(-1))
        } finally {
            reader.close()
        }
    }

    @Test
    fun `invalidate is safe before any read and repeatedly`() = runTest {
        val reader = StreamTilePackReader({ packWithEntries(0) }, budget)
        try {
            reader.invalidate()
            reader.invalidate()
            assertNotNull("the pack must reopen after invalidation", reader.tile(0))
            reader.invalidate()
        } finally {
            reader.close()
        }
    }

    @Test
    fun `close releases open archive and blocks subsequent reads`() = runTest {
        val pack = packWithEntries(0)
        var providerCalls = 0
        val reader = StreamTilePackReader(
            packFileProvider = {
                providerCalls += 1
                pack
            },
            cacheBudgetBytes = budget,
        )

        assertNotNull(reader.tile(0))
        assertEquals(1, providerCalls)

        reader.close()
        reader.close()

        assertNull(reader.tile(0))
        assertEquals(1, providerCalls)
        assertTrue("closed archive handle must not lock the pack file", pack.delete())
    }

    @Test
    fun `close during in-flight open closes newly opened archive immediately`() = runTest {
        val pack = packWithEntries(0)
        lateinit var reader: StreamTilePackReader
        reader = StreamTilePackReader(
            packFileProvider = {
                // Simulates Activity.onDestroy calling close() while IO is opening the pack.
                reader.close()
                pack
            },
            cacheBudgetBytes = budget,
        )

        assertNull(reader.tile(0))
        assertTrue("archive opened during teardown race must be closed immediately", pack.delete())
        assertNull(reader.tile(0))
    }

    @Test
    fun `invalidate after close does not reopen reader`() = runTest {
        val pack = packWithEntries(0)
        val reader = StreamTilePackReader({ pack }, budget)

        assertNotNull(reader.tile(0))
        reader.close()
        reader.invalidate()

        assertNull(reader.tile(0))
        assertTrue("pack file must stay unlocked after invalidate on closed reader", pack.delete())
    }

    @Test
    fun `budget stays inside the clamp`() {
        assertTrue(budget >= 4 * 1024 * 1024)
        assertTrue(budget <= 24 * 1024 * 1024)
    }
}
