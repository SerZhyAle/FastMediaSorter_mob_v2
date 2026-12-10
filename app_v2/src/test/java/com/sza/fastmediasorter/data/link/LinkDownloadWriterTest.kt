package com.sza.fastmediasorter.data.link

import android.content.Context
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.transfer.FileExistsException
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationCategory
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.local.LocalSink
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * S5259: SYSTEM-SHARING 0.2 rules 4 & 6 - Downloads saves must never overwrite an existing file and
 * must advance to the next free numbered name when the storage layer reports a collision.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LinkDownloadWriterTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun saveToDownloads_never_overwrites_and_advances_to_next_free_name() = runTest {
        val context: Context = mockk()
        val cacheDir = folder.newFolder("cache")
        every { context.cacheDir } returns cacheDir
        val fileOperationUseCase: FileOperationUseCase = mockk()
        val getDestinationsUseCase: GetDestinationsUseCase = mockk()
        val networkStateMonitor: NetworkStateMonitor = mockk()
        val destinationWriter: LocalDestinationWriter = mockk()
        val sinkBuffer = ByteArrayOutputStream()
        val sink = object : LocalSink {
            override val outputStream: OutputStream = sinkBuffer
            override suspend fun commit(): Result<String> = Result.success("content://downloads/2")
            override suspend fun abort() = Unit
        }
        coEvery {
            destinationWriter.open(
                match { it is LocalDestinationCategory.PublicCollection && it.displayName == "clip.mp4" },
                overwrite = false,
            )
        } returns Result.failure(FileExistsException("clip.mp4", "content://downloads/1", isMove = false))
        coEvery {
            destinationWriter.open(
                match { it is LocalDestinationCategory.PublicCollection && it.displayName == "clip (2).mp4" },
                overwrite = false,
            )
        } returns Result.success(sink)

        val writer = LinkDownloadWriter(
            context = context,
            fileOperationUseCase = fileOperationUseCase,
            getDestinationsUseCase = getDestinationsUseCase,
            networkStateMonitor = networkStateMonitor,
            destinationWriter = destinationWriter,
        )
        val validPngBytes = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
            0x00,
            0x00,
            0x00,
            0x0D,
            0x49,
            0x48,
            0x44,
            0x52,
        )

        val result = writer.writeFromStream(
            stream = ByteArrayInputStream(validPngBytes),
            mime = "image/png",
            suggestedFileName = "clip.mp4",
            resourceId = null,
            onBytesCopied = {},
        )

        assertTrue(
            "Expected FellBackToDownloads, got $result",
            result is LinkDownloadWriter.WriteResult.FellBackToDownloads,
        )
        val saved = result as LinkDownloadWriter.WriteResult.FellBackToDownloads
        assertEquals("clip (2).mp4", saved.fileName)
        assertEquals("content://downloads/2", saved.destinationUri.toString())
        assertEquals(validPngBytes.size, sinkBuffer.size())
        coVerify(exactly = 0) { destinationWriter.open(any(), overwrite = true) }
    }

    @Test
    fun saveToDownloads_exhausted_returns_Failed_instead_of_FellBackToDownloads() = runTest {
        val context: Context = mockk()
        val cacheDir = folder.newFolder("cache_exhausted")
        every { context.cacheDir } returns cacheDir
        val destinationWriter: LocalDestinationWriter = mockk()
        coEvery {
            destinationWriter.open(any(), overwrite = false)
        } returns Result.failure(FileExistsException("photo.heic", "content://downloads/1", isMove = false))

        val writer = LinkDownloadWriter(
            context = context,
            fileOperationUseCase = mockk(),
            getDestinationsUseCase = mockk(),
            networkStateMonitor = mockk(),
            destinationWriter = destinationWriter,
        )
        val validPngBytes = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
            0x00,
            0x00,
            0x00,
            0x0D,
            0x49,
            0x48,
            0x44,
            0x52,
        )

        val result = writer.writeFromStream(
            stream = ByteArrayInputStream(validPngBytes),
            mime = "image/jpeg",
            suggestedFileName = "photo.heic",
            resourceId = null,
            onBytesCopied = {},
        )

        assertTrue(
            "Expected Failed when Downloads sink cannot be opened, got $result",
            result is LinkDownloadWriter.WriteResult.Failed,
        )
    }
}
