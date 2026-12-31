package com.sza.fastmediasorter.data.network

import android.content.Context
import com.sza.fastmediasorter.data.network.model.SmbResult
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class SmbMediaScannerListingFailureTest {

    private val smbClient: SmbClient = mockk()
    private val credentialsRepository: NetworkCredentialsRepository = mockk()
    private val context: Context = mockk(relaxed = true)

    private val scanner = SmbMediaScanner(smbClient, credentialsRepository, context)

    @Test
    fun `listDirectoryContents throws when the share does not answer`() = runTest {
        coEvery { credentialsRepository.getByCredentialId("cred") } returns null
        coEvery { smbClient.scanMediaFiles(any(), any(), any(), any(), any(), any()) } returns
            SmbResult.Error(MESSAGE, IOException(MESSAGE))

        val failure = runCatching {
            scanner.listDirectoryContents(
                path = "smb://10.0.2.2:445/share",
                supportedTypes = setOf(MediaType.IMAGE),
                credentialsId = "cred",
            )
        }.exceptionOrNull()

        assertEquals(MESSAGE, failure?.message)
    }

    private companion object {
        const val MESSAGE = "Server is not responding"
    }
}
