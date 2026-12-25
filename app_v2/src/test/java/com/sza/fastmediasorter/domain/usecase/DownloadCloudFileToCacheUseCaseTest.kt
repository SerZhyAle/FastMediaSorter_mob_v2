package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.cache.UnifiedFileCache
import com.sza.fastmediasorter.data.cloud.CloudAuthenticationHelper
import com.sza.fastmediasorter.data.cloud.CloudPathParser
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.CloudStorageClient
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadCloudFileToCacheUseCaseTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val parser = CloudPathParser()
    private lateinit var authHelper: CloudAuthenticationHelper
    private lateinit var fileCache: UnifiedFileCache
    private lateinit var cloudClient: CloudStorageClient
    private lateinit var useCase: DownloadCloudFileToCacheUseCase

    @Before
    fun setUp() {
        authHelper = mockk()
        fileCache = mockk()
        cloudClient = mockk()
        useCase = DownloadCloudFileToCacheUseCase(
            cloudPathParser = parser,
            cloudAuthHelper = Lazy { authHelper },
            fileCache = fileCache,
            ioDispatcher = UnconfinedTestDispatcher(),
        )
    }

    @Test
    fun `cache hit returns existing file without invoking cloud auth`() = runTest {
        val path = "cloud://google_drive/file123"
        val cached = tempFolder.newFile("cached_hit.mp3")
        every { fileCache.getCachedFile(path, SAMPLE_SIZE) } returns cached

        val result = useCase.execute(path, SAMPLE_SIZE, "song.mp3")

        assertEquals(cached, result)
        coVerify(exactly = 0) { authHelper.executeWithAutoReauth<Boolean>(any<CloudPathParser.CloudPathInfo>(), any()) }
    }

    @Test
    fun `downloads google drive track to cache on miss`() = runTest {
        val path = "cloud://google_drive/1AbCdEfGh"
        val dest = File(tempFolder.root, "gdrive_dest.mp3")
        val payload = "mp3-bytes".toByteArray()
        stubCacheMiss(path, payload.size.toLong(), dest)
        stubDownload(CloudProvider.GOOGLE_DRIVE, "1AbCdEfGh") { out ->
            out.write(payload)
            CloudResult.Success(true)
        }

        val result = useCase.execute(path, payload.size.toLong(), "track.mp3")

        assertEquals(dest, result)
        assertTrue(dest.exists())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `downloads dropbox nested path and legacy single slash path`() = runTest {
        val path = "cloud:/dropbox/Music/ambient.mp3"
        val dest = File(tempFolder.root, "dropbox_dest.mp3")
        val payload = "dropbox-audio".toByteArray()
        stubCacheMiss(path, payload.size.toLong(), dest)
        stubDownload(CloudProvider.DROPBOX, "/Music/ambient.mp3") { out ->
            out.write(payload)
            CloudResult.Success(true)
        }

        val result = useCase.execute(path, payload.size.toLong(), "ambient.mp3")

        assertEquals(dest, result)
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `downloads onedrive track when fileSize is zero without cache lookup`() = runTest {
        val path = "cloud://onedrive/item-42"
        val dest = File(tempFolder.root, "onedrive_dest.mp3")
        val payload = "onedrive-audio".toByteArray()
        every { fileCache.createStagingFile(path, 0L) } returns dest
        every { fileCache.commitStagingFile(path, 0L, dest) } returns dest
        stubDownload(CloudProvider.ONEDRIVE, "item-42") { out ->
            out.write(payload)
            CloudResult.Success(true)
        }

        val result = useCase.execute(path, 0L, "song.mp3")

        assertEquals(dest, result)
        verify(exactly = 0) { fileCache.getCachedFile(any(), any()) }
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `invalid cloud path or blank fileId returns null`() = runTest {
        every { fileCache.getCachedFile(any(), any()) } returns null

        assertNull(useCase.execute("smb://host/share/song.mp3", SAMPLE_SIZE))
        assertNull(useCase.execute("cloud://dropbox", SAMPLE_SIZE))
        coVerify(exactly = 0) { authHelper.executeWithAutoReauth<Boolean>(any<CloudPathParser.CloudPathInfo>(), any()) }
    }

    @Test
    fun `cloud error deletes partial cache file and returns null`() = runTest {
        val path = "cloud://google_drive/broken_id"
        val dest = File(tempFolder.root, "partial_err.mp3")
        stubCacheMiss(path, SAMPLE_SIZE, dest)
        stubDownload(CloudProvider.GOOGLE_DRIVE, "broken_id") { out ->
            out.write("partial".toByteArray())
            CloudResult.Error("HTTP 500")
        }

        val result = useCase.execute(path, SAMPLE_SIZE, "broken.mp3")

        assertNull(result)
        assertFalse(dest.exists())
    }

    @Test
    fun `reauth failure returning null deletes partial cache file`() = runTest {
        val path = "cloud://onedrive/auth_expired"
        val dest = File(tempFolder.root, "partial_auth.mp3")
        stubCacheMiss(path, SAMPLE_SIZE, dest)
        coEvery {
            authHelper.executeWithAutoReauth<Boolean>(infoOf(CloudProvider.ONEDRIVE), any())
        } returns null

        val result = useCase.execute(path, SAMPLE_SIZE, "song.mp3")

        assertNull(result)
        assertFalse(dest.exists())
    }

    @Test
    fun `cancellation deletes partial cache file and rethrows CancellationException`() = runTest {
        val path = "cloud://google_drive/cancelled_id"
        val dest = File(tempFolder.root, "partial_cancel.mp3")
        stubCacheMiss(path, SAMPLE_SIZE, dest)
        stubDownload(CloudProvider.GOOGLE_DRIVE, "cancelled_id") { out ->
            out.write("half-track".toByteArray())
            throw CancellationException("slideshow stopped")
        }

        var caught = false
        try {
            useCase.execute(path, SAMPLE_SIZE, "cancelled.mp3")
        } catch (_: CancellationException) {
            caught = true
        }

        assertTrue(caught)
        assertFalse(dest.exists())
    }

    /** Matches the account-aware overload for every location of [provider], whatever its account. */
    private fun io.mockk.MockKMatcherScope.infoOf(provider: CloudProvider): CloudPathParser.CloudPathInfo =
        match { it.provider == provider }

    private fun stubCacheMiss(path: String, size: Long, dest: File) {
        every { fileCache.getCachedFile(path, size) } returns null
        every { fileCache.createStagingFile(path, size) } returns dest
        every { fileCache.commitStagingFile(path, size, dest) } returns dest
    }

    private fun stubDownload(
        provider: CloudProvider,
        expectedFileId: String,
        action: (OutputStream) -> CloudResult<Boolean>,
    ) {
        coEvery { authHelper.executeWithAutoReauth<Boolean>(infoOf(provider), any()) } coAnswers {
            val op = secondArg<suspend (CloudStorageClient) -> CloudResult<Boolean>>()
            op(cloudClient)
        }
        coEvery { cloudClient.downloadFile(expectedFileId, any(), null) } answers {
            action(secondArg())
        }
    }

    private companion object {
        const val SAMPLE_SIZE = 4096L
    }
}
