package com.sza.fastmediasorter.data.cloud

import android.content.Context
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream

class CloudDownloadUseCaseOverwriteTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var smbClient: SmbClient
    private lateinit var sftpClient: SftpClient
    private lateinit var ftpClient: FtpClient
    private lateinit var cloudPathParser: CloudPathParser
    private lateinit var credentialsResolver: NetworkCredentialsResolver
    private lateinit var cloudAuthHelper: CloudAuthenticationHelper
    private lateinit var useCase: CloudDownloadUseCase

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        val cacheDir = tempFolder.newFolder("cache")
        every { context.cacheDir } returns cacheDir
        smbClient = mockk(relaxed = true)
        sftpClient = mockk(relaxed = true)
        ftpClient = mockk(relaxed = true)
        // A spy, not a strict mock: the use case also classifies the local destination through isCloudPath.
        cloudPathParser = spyk(CloudPathParser())
        credentialsResolver = mockk(relaxed = true)
        cloudAuthHelper = mockk()
        mockkObject(MediaStoreNotifier)
        every { MediaStoreNotifier.notifyFile(any(), any(), any()) } returns Unit
        useCase = CloudDownloadUseCase(
            context = context,
            smbClient = smbClient,
            sftpClient = sftpClient,
            ftpClient = ftpClient,
            cloudPathParser = cloudPathParser,
            networkCredentialsResolver = credentialsResolver,
            cloudAuthHelper = cloudAuthHelper
        )
    }

    @After
    fun tearDown() {
        unmockkObject(MediaStoreNotifier)
    }

    // normalizeNetworkPath drops one leading slash. A device process runs in "/", so the rest still resolves; a host
    // JVM runs in the module directory, so the doubled form keeps the temp folder absolute on Linux too.
    private fun destPathOf(dir: File): String = "/" + dir.absolutePath

    @Test
    fun `downloadToPublic refuses overwriting existing local file by default`() = runTest {
        val destDir = tempFolder.newFolder("dest")
        val targetFile = File(destDir, "sample.jpg").apply { writeText("original") }
        val cloudPath = "cloud://google_drive/folder/file-1"
        every { cloudPathParser.parseCloudPath(cloudPath) } returns CloudPathParser.CloudPathInfo(
            provider = CloudProvider.GOOGLE_DRIVE,
            folderId = "folder",
            fileId = "file-1"
        )

        val result = useCase.downloadToPublic(
            cloudPath = cloudPath,
            destPath = destPathOf(destDir),
            fileName = "sample.jpg"
        )

        assertFalse(result)
        assertEquals("original", targetFile.readText())
        coVerify(exactly = 0) { cloudAuthHelper.executeWithAutoReauth<Boolean>(any(), any()) }
    }

    @Test
    fun `downloadToPublic replaces existing local file when overwrite is true`() = runTest {
        val destDir = tempFolder.newFolder("dest-overwrite")
        val targetFile = File(destDir, "sample.jpg").apply { writeText("original") }
        val cloudPath = "cloud://google_drive/folder/file-1"
        val mockClient = mockk<CloudStorageClient>()
        every { cloudPathParser.parseCloudPath(cloudPath) } returns CloudPathParser.CloudPathInfo(
            provider = CloudProvider.GOOGLE_DRIVE,
            folderId = "folder",
            fileId = "file-1"
        )
        coEvery {
            mockClient.downloadFile(any(), any(), any())
        } coAnswers {
            secondArg<OutputStream>().write("updated".toByteArray())
            CloudResult.Success(true)
        }
        coEvery {
            cloudAuthHelper.executeWithAutoReauth<Boolean>(CloudProvider.GOOGLE_DRIVE, any())
        } coAnswers {
            val block = secondArg<suspend (CloudStorageClient) -> CloudResult<Boolean>>()
            block(mockClient)
        }

        val result = useCase.downloadToPublic(
            cloudPath = cloudPath,
            destPath = destPathOf(destDir),
            fileName = "sample.jpg",
            overwrite = true
        )

        assertTrue(result)
        assertEquals("updated", targetFile.readText())
    }
}
