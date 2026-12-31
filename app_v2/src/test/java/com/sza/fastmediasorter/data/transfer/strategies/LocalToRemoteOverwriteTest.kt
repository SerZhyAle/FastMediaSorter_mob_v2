package com.sza.fastmediasorter.data.transfer.strategies

import android.net.Uri
import com.sza.fastmediasorter.data.cloud.NetworkCredentialsResolver
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.InputStream

/**
 * The overwrite flag of the local-to-FTP and local-to-SFTP uploads: with `overwrite = false` a taken
 * name, or a destination that cannot be asked, must send nothing. Robolectric supplies android.net.Uri.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalToRemoteOverwriteTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val ftpClient = mockk<FtpClient>(relaxed = true)
    private val sftpClient = mockk<SftpClient>(relaxed = true)

    // region FTP

    @Test
    fun `ftp uploads under a free name`() = runBlocking {
        givenFtpListing(Result.success(listOf("other.jpg")))

        assertTrue(uploadOverFtp(overwrite = false))
        verifyFtpUploads(count = 1)
    }

    @Test
    fun `ftp refuses a taken name`() = runBlocking {
        givenFtpListing(Result.success(listOf("shot.jpg")))

        assertFalse(uploadOverFtp(overwrite = false))
        verifyFtpUploads(count = 0)
    }

    @Test
    fun `ftp refuses when the folder cannot be listed`() = runBlocking {
        givenFtpListing(Result.failure(IOException("no listing")))

        assertFalse(uploadOverFtp(overwrite = false))
        verifyFtpUploads(count = 0)
    }

    @Test
    fun `ftp overwrite writes without asking`() = runBlocking {
        givenFtpListing(Result.success(listOf("shot.jpg")))

        assertTrue(uploadOverFtp(overwrite = true))
        verifyFtpUploads(count = 1)
        coVerify(exactly = 0) { ftpClient.listFiles(any()) }
    }

    // endregion

    // region SFTP

    @Test
    fun `sftp uploads under a free name`() = runBlocking {
        givenSftpExists(Result.success(false))

        assertTrue(uploadOverSftp(overwrite = false))
        verifySftpUploads(count = 1)
    }

    @Test
    fun `sftp refuses a taken name`() = runBlocking {
        givenSftpExists(Result.success(true))

        assertFalse(uploadOverSftp(overwrite = false))
        verifySftpUploads(count = 0)
    }

    @Test
    fun `sftp refuses when the existence query fails`() = runBlocking {
        givenSftpExists(Result.failure(IOException("no answer")))

        assertFalse(uploadOverSftp(overwrite = false))
        verifySftpUploads(count = 0)
    }

    @Test
    fun `sftp overwrite writes without asking`() = runBlocking {
        givenSftpExists(Result.success(true))

        assertTrue(uploadOverSftp(overwrite = true))
        verifySftpUploads(count = 1)
        coVerify(exactly = 0) { sftpClient.exists(any(), any()) }
    }

    // endregion

    private fun givenFtpListing(listing: Result<List<String>>) {
        coEvery { ftpClient.connect(any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { ftpClient.listFiles("/dir") } returns listing
        coEvery { ftpClient.uploadFile(any(), any(), any(), any()) } returns Result.success(Unit)
    }

    private fun givenSftpExists(answer: Result<Boolean>) {
        coEvery { sftpClient.exists(any(), "/dir/shot.jpg") } returns answer
        coEvery {
            sftpClient.uploadFile(any(), any(), any<InputStream>(), any(), any(), any(), any(), any())
        } returns Result.success(Unit)
    }

    private suspend fun uploadOverFtp(overwrite: Boolean): Boolean =
        LocalToFtpStrategy(mockk(), ftpClient, resolverFor(FTP_PORT))
            .copy(sourceUri(), Uri.parse("ftp://host:$FTP_PORT/dir/shot.jpg"), overwrite, null, null)

    private suspend fun uploadOverSftp(overwrite: Boolean): Boolean =
        LocalToSftpStrategy(mockk(), sftpClient, resolverFor(SFTP_PORT))
            .copy(sourceUri(), Uri.parse("sftp://host:$SFTP_PORT/dir/shot.jpg"), overwrite, null, null)

    private fun verifyFtpUploads(count: Int) {
        coVerify(exactly = count) { ftpClient.uploadFile(any(), any(), any(), any()) }
    }

    private fun verifySftpUploads(count: Int) {
        coVerify(exactly = count) {
            sftpClient.uploadFile(any(), any(), any<InputStream>(), any(), any(), any(), any(), any())
        }
    }

    private fun resolverFor(port: Int): NetworkCredentialsResolver {
        val resolver = mockk<NetworkCredentialsResolver>()
        coEvery { resolver.getCredentials(any()) } returns
            NetworkCredentialsResolver.NetworkCredentials("host", port, "u", "p")
        return resolver
    }

    private fun sourceUri(): Uri = Uri.fromFile(temporaryFolder.newFile().apply { writeText("x") })

    private companion object {
        const val FTP_PORT = 21
        const val SFTP_PORT = 22
    }
}
