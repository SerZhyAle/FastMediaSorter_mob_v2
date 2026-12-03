package com.sza.fastmediasorter.data.transfer.access

import android.net.Uri
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Pins the file:// branch of [LocalFileAccess.exists]. Robolectric supplies android.net.Uri.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalFileAccessTest {

    @Test
    fun `exists is true for a present file`() = runBlocking {
        val tmp = File.createTempFile("faTest", ".txt").apply { deleteOnExit() }

        assertTrue(LocalFileAccess(mockk(relaxed = true)).exists(Uri.fromFile(tmp)))
    }

    @Test
    fun `exists is false for a missing file`() = runBlocking {
        val missing = Uri.fromFile(File("/tmp/does-not-exist-${System.nanoTime()}"))

        assertFalse(LocalFileAccess(mockk(relaxed = true)).exists(missing))
    }
}
