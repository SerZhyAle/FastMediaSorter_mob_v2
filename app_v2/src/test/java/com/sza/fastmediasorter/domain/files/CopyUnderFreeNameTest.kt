package com.sza.fastmediasorter.domain.files

import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** S5124: a name the destination already holds is neither overwritten nor reported as written. */
class CopyUnderFreeNameTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val useCase = mockk<FileOperationUseCase>()
    private val destination = File("smb://host/share")
    private val written = FileOperationResult.Success(1, FileOperation.Delete(emptyList()))
    private val skipped = FileOperationResult.Success(0, FileOperation.Delete(emptyList()), skippedCount = 1)

    @Test
    fun `a free name is written as requested`() = runTest {
        coEvery { useCase.execute(any()) } returns written

        val copy = useCase.copyUnderFreeName(source(), destination, "crop.jpg")

        assertTrue(copy.isCopied)
        assertEquals("crop.jpg", copy.file.name)
    }

    @Test
    fun `taken names move on to the next ordinal`() = runTest {
        coEvery { useCase.execute(any()) } returnsMany listOf(skipped, skipped, written)

        val copy = useCase.copyUnderFreeName(source(), destination, "crop.jpg")

        assertTrue(copy.isCopied)
        assertEquals("crop (3).jpg", copy.file.name)
        assertTrue(copy.file.exists())
    }

    @Test
    fun `a transfer failure is returned without a second attempt`() = runTest {
        coEvery { useCase.execute(any()) } returns FileOperationResult.Failure("network down")

        val copy = useCase.copyUnderFreeName(source(), destination, "crop.jpg")

        assertFalse(copy.isCopied)
        coVerify(exactly = 1) { useCase.execute(any()) }
    }

    private fun source(): File = tempFolder.newFile("temp.jpg")
}
