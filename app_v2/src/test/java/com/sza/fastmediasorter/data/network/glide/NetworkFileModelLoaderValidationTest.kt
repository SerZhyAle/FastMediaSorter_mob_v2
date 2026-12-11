package com.sza.fastmediasorter.data.network.glide

import com.bumptech.glide.Priority
import com.bumptech.glide.load.data.DataFetcher
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/**
 * S5271: PNG magic-byte validation must accept what BitmapFactory decodes - trailing bytes after
 * IEND and ancillary chunk CRC mismatches - and an SFTP read that fails validation gets the same
 * single retry FTP has, instead of being persisted as a permanently corrupted file.
 */
class NetworkFileModelLoaderValidationTest {

    private val pngSignature = byteArrayOf(
        0x89.toByte(),
        0x50.toByte(),
        0x4E.toByte(),
        0x47.toByte(),
        0x0D.toByte(),
        0x0A.toByte(),
        0x1A.toByte(),
        0x0A.toByte()
    )

    private fun fetcher() = NetworkFileDataFetcher(
        NetworkFileData(path = "sftp://host:22/dir/a.png"),
        mockk(),
        mockk(),
        mockk(),
        mockk()
    )

    private fun writeIntBigEndian(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    private fun pngChunk(type: String, payload: ByteArray, corruptCrc: Boolean = false): ByteArray {
        val chunk = ByteArray(payload.size + 12)
        writeIntBigEndian(chunk, 0, payload.size)
        repeat(4) { chunk[4 + it] = type[it].code.toByte() }
        System.arraycopy(payload, 0, chunk, 8, payload.size)
        val crc = CRC32()
        crc.update(chunk, 4, payload.size + 4)
        val storedCrc = if (corruptCrc) crc.value.toInt() + 1 else crc.value.toInt()
        writeIntBigEndian(chunk, payload.size + 8, storedCrc)
        return chunk
    }

    private fun ihdrPayload(): ByteArray {
        // Minimal IHDR: 1x1 RGBA, 8-bit depth, defaults for the rest.
        val ihdr = ByteArray(13)
        writeIntBigEndian(ihdr, 0, 1)
        writeIntBigEndian(ihdr, 4, 1)
        ihdr[8] = 8.toByte()
        ihdr[9] = 6.toByte()
        return ihdr
    }

    private fun validPng(): ByteArray =
        pngSignature + pngChunk("IHDR", ihdrPayload()) +
            pngChunk("IDAT", byteArrayOf(1, 2, 3)) + pngChunk("IEND", ByteArray(0))

    @Test
    fun `png ending exactly at IEND is accepted`() {
        val fetcher = fetcher()
        val png = validPng()
        assertTrue(fetcher.acceptsPngData(png))
        assertTrue(fetcher.acceptsImageData(png))
        assertNull(fetcher.lastValidationFailureReason)
    }

    @Test
    fun `png with trailing bytes after IEND is accepted`() {
        val fetcher = fetcher()
        val png = validPng() + byteArrayOf(0x00, 0x01, 0x02)
        assertTrue(fetcher.acceptsPngData(png))
        assertTrue(fetcher.acceptsImageData(png))
        assertNull(fetcher.lastValidationFailureReason)
    }

    @Test
    fun `png with corrupted ancillary chunk CRC is accepted`() {
        val fetcher = fetcher()
        val png = pngSignature + pngChunk("IHDR", ihdrPayload()) +
            pngChunk("tEXt", "comment".toByteArray(), corruptCrc = true) +
            pngChunk("IDAT", byteArrayOf(1, 2, 3)) + pngChunk("IEND", ByteArray(0))
        assertTrue(fetcher.acceptsPngData(png))
        assertTrue(fetcher.acceptsImageData(png))
    }

    @Test
    fun `png with corrupted critical chunk CRC is rejected with a reason`() {
        val fetcher = fetcher()
        val png = pngSignature + pngChunk("IHDR", ihdrPayload()) +
            pngChunk("IDAT", byteArrayOf(1, 2, 3), corruptCrc = true) + pngChunk("IEND", ByteArray(0))
        assertTrue(!fetcher.acceptsPngData(png))
        assertEquals("PNG CRC mismatch in critical chunk at offset 33", fetcher.lastValidationFailureReason)
    }

    @Test
    fun `truncated png is rejected with a reason`() {
        val fetcher = fetcher()
        val full = validPng()
        val truncated = full.copyOfRange(0, full.size - 6)
        assertTrue(!fetcher.acceptsPngData(truncated))
        // Cutting into the IEND frame leaves less than a chunk header, which the validator reports as
        // a broken chunk chain; a cut inside a payload reports "truncated". Both are the truncation path.
        val reason = fetcher.lastValidationFailureReason.orEmpty()
        assertTrue(
            "expected a truncation reason, got: $reason",
            reason.contains("truncated") || reason.contains("no complete chunk chain")
        )
    }

    @Test
    fun `sftp fetch is retried once when the first read fails validation`() {
        val valid = validPng() + byteArrayOf(0x00, 0x01, 0x02)
        val corrupted = pngSignature + pngChunk("IHDR", ihdrPayload()) +
            pngChunk("IDAT", byteArrayOf(1, 2, 3), corruptCrc = true) + pngChunk("IEND", ByteArray(0))
        val sftpClient = mockk<SftpClient>()
        coEvery { sftpClient.readFileBytes(any(), any(), any()) } returnsMany listOf(
            Result.success(corrupted),
            Result.success(valid)
        )
        val credentialsRepository = mockk<NetworkCredentialsRepository>()
        coEvery { credentialsRepository.getByResourcePath(any()) } returns NetworkCredentialsEntity(
            credentialId = "cred-1",
            type = "SFTP",
            server = "host",
            port = 22,
            username = "user",
            encryptedPassword = "plaintext-fallback"
        )
        val data = NetworkFileData(path = "sftp://host:22/dir/a.png", size = valid.size.toLong())
        val fetcher = NetworkFileDataFetcher(data, mockk(), sftpClient, mockk(), credentialsRepository)

        val done = CountDownLatch(1)
        var stream: InputStream? = null
        var failure: Exception? = null
        fetcher.loadData(
            Priority.IMMEDIATE,
            object : DataFetcher.DataCallback<InputStream> {
                override fun onDataReady(data: InputStream?) {
                    stream = data
                    done.countDown()
                }

                override fun onLoadFailed(e: Exception) {
                    failure = e
                    done.countDown()
                }
            }
        )
        assertTrue("loadData callback never fired", done.await(10, TimeUnit.SECONDS))
        assertNull(failure)
        assertTrue(valid.contentEquals(stream?.readBytes()))
        coVerify(exactly = 2) { sftpClient.readFileBytes(any(), any(), any()) }
    }
}
