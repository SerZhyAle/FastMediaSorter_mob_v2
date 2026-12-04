package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry
import com.sza.fastmediasorter.data.local.staging.StagedKind
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.testing.fakes.FakeResourceRepository
import com.sza.fastmediasorter.util.InPlaceFileReplacer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SaveDrawingUseCaseTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fileOperationUseCase = mockk<FileOperationUseCase>()
    private val stagingRegistry = LocalStagingRegistry()
    private val resourceRepository = FakeResourceRepository()

    private lateinit var useCase: SaveDrawingUseCase

    private val bytes = byteArrayOf(1, 2, 3, 4)

    @Before
    fun setup() {
        useCase = SaveDrawingUseCase(fileOperationUseCase, stagingRegistry, resourceRepository, mockk(relaxed = true))
    }

    private fun seedLocalFile(name: String, content: ByteArray = byteArrayOf(9)): File =
        tempFolder.newFile(name).apply { writeBytes(content) }

    // S5125 gave the replacement sibling a free name, so no file squatting on it can block the write any more;
    // the sibling is refused at its open instead, with an error that is not a permission refusal.
    private suspend fun <T> withSiblingRefused(block: suspend () -> T): T {
        mockkObject(InPlaceFileReplacer)
        every { InPlaceFileReplacer.replace(any(), any(), any()) } answers {
            InPlaceFileReplacer.replaceInternal(
                target = firstArg(),
                tag = secondArg(),
                openSibling = { throw IOException("sibling refused") },
                fallbackStageDir = null,
                write = thirdArg(),
            )
        }
        return try {
            block()
        } finally {
            unmockkObject(InPlaceFileReplacer)
        }
    }

    @Test
    fun `plain local drawing writes bytes and keeps name when unchanged`() = runTest {
        val current = seedLocalFile("drawing.jpg")

        val result = useCase(current, intendedName = "drawing.jpg", imageBytes = bytes, keepEditableCopy = false)

        val outcome = result.getOrThrow()
        assertEquals("drawing.jpg", outcome.finalName)
        assertFalse(outcome.renamedDueToConflict)
        assertTrue(outcome.isLocalSaveOnly)
        assertEquals(current.absolutePath, outcome.finalPath)
        assertTrue(bytes.contentEquals(File(outcome.finalPath).readBytes()))
    }

    @Test
    fun `plain local drawing leaves no temporary sibling after the save`() = runTest {
        val current = seedLocalFile("clean.jpg")

        useCase(current, intendedName = "clean.jpg", imageBytes = bytes, keepEditableCopy = false).getOrThrow()

        assertEquals(listOf("clean.jpg"), current.parentFile!!.list()!!.toList())
    }

    @Test
    fun `plain local drawing keeps the previous bytes when the replacement cannot be written`() = runTest {
        val previous = byteArrayOf(7, 7, 7)
        val current = seedLocalFile("keep.jpg", previous)

        val result = withSiblingRefused {
            useCase(current, intendedName = "keep.jpg", imageBytes = bytes, keepEditableCopy = false)
        }

        assertTrue(result.isFailure)
        assertTrue(previous.contentEquals(current.readBytes()))
    }

    @Test
    fun `deferred local drawing keeps the previous bytes and staging entry when the write fails`() = runTest {
        val previous = byteArrayOf(5, 5)
        val current = seedLocalFile("held.jpg", previous)
        stagingRegistry.register(
            file = current,
            targetResourceId = 7L,
            targetParentPath = current.parent!!,
            intendedName = "held.jpg",
            kind = StagedKind.DRAWING,
            location = LocalStagingRegistry.Location.LOCAL_DEFERRED,
        )

        val result = withSiblingRefused {
            useCase(current, intendedName = "held.jpg", imageBytes = bytes, keepEditableCopy = false)
        }

        assertTrue(result.isFailure)
        assertTrue(previous.contentEquals(current.readBytes()))
        assertNotNull(stagingRegistry.lookup(current))
    }

    @Test
    fun `plain local drawing renames to new free name and removes old file`() = runTest {
        val current = seedLocalFile("old.jpg")

        val result = useCase(current, intendedName = "renamed.jpg", imageBytes = bytes, keepEditableCopy = false)

        val outcome = result.getOrThrow()
        assertEquals("renamed.jpg", outcome.finalName)
        assertFalse(outcome.renamedDueToConflict)
        assertFalse(current.exists())
        assertTrue(File(current.parentFile, "renamed.jpg").exists())
    }

    @Test
    fun `plain local drawing applies ordinal on name conflict`() = runTest {
        val current = seedLocalFile("source.jpg")
        // Pre-existing collision target.
        File(current.parentFile, "target.jpg").writeBytes(byteArrayOf(0))

        val result = useCase(current, intendedName = "target.jpg", imageBytes = bytes, keepEditableCopy = false)

        val outcome = result.getOrThrow()
        assertTrue(outcome.renamedDueToConflict)
        assertEquals("target (2).jpg", outcome.finalName)
    }

    @Test
    fun `deferred local drawing unregisters staging entry on save`() = runTest {
        val current = seedLocalFile("deferred.jpg")
        stagingRegistry.register(
            file = current,
            targetResourceId = 7L,
            targetParentPath = current.parent!!,
            intendedName = "deferred.jpg",
            kind = StagedKind.DRAWING,
            location = LocalStagingRegistry.Location.LOCAL_DEFERRED,
        )

        val result = useCase(current, intendedName = "deferred.jpg", imageBytes = bytes, keepEditableCopy = false)

        assertTrue(result.getOrThrow().isLocalSaveOnly)
        assertNull(stagingRegistry.lookup(current))
    }

    @Test
    fun `network staged drawing on copy success without editable copy reports remote save`() = runTest {
        val sessionDir = tempFolder.newFolder("drawing_session_1")
        val current = File(sessionDir, "net.jpg").apply { writeBytes(byteArrayOf(9)) }
        resourceRepository.setResources(listOf(createMediaResource(id = 3L, credentialsId = "cred-1")))
        stagingRegistry.register(
            file = current,
            targetResourceId = 3L,
            targetParentPath = "smb://host/share/dir",
            intendedName = "net.jpg",
            kind = StagedKind.DRAWING,
            location = LocalStagingRegistry.Location.NETWORK_STAGED,
        )
        coEvery { fileOperationUseCase.execute(any()) } returns
            FileOperationResult.Success(1, FileOperation.Delete(emptyList()))

        val result = useCase(current, intendedName = "net.jpg", imageBytes = bytes, keepEditableCopy = false)

        val outcome = result.getOrThrow()
        assertFalse(outcome.isLocalSaveOnly)
        assertNull(outcome.remoteFailureMessage)
        assertNull(outcome.editableLocalPath)
        assertEquals("smb://host/share/dir/net.jpg", outcome.finalPath)
    }

    @Test
    fun `network staged drawing keeps editable copy re-registers staging entry`() = runTest {
        val sessionDir = tempFolder.newFolder("drawing_session_2")
        val current = File(sessionDir, "keep.jpg").apply { writeBytes(byteArrayOf(9)) }
        resourceRepository.setResources(listOf(createMediaResource(id = 4L)))
        stagingRegistry.register(
            file = current,
            targetResourceId = 4L,
            targetParentPath = "ftp://host/dir",
            intendedName = "keep.jpg",
            kind = StagedKind.DRAWING,
            location = LocalStagingRegistry.Location.NETWORK_STAGED,
        )
        coEvery { fileOperationUseCase.execute(any()) } returns
            FileOperationResult.Success(1, FileOperation.Delete(emptyList()))

        val outcome = useCase(current, intendedName = "keep.jpg", imageBytes = bytes, keepEditableCopy = true).getOrThrow()

        assertFalse(outcome.isLocalSaveOnly)
        assertEquals(outcome.editableLocalPath, current.absolutePath)
        assertTrue(stagingRegistry.snapshot().any { it.localFile.absolutePath == current.absolutePath })
    }

    @Test
    fun `network staged drawing on copy failure falls back to local and keeps staging`() = runTest {
        val sessionDir = tempFolder.newFolder("drawing_session_3")
        val current = File(sessionDir, "fail.jpg").apply { writeBytes(byteArrayOf(9)) }
        resourceRepository.setResources(listOf(createMediaResource(id = 5L)))
        stagingRegistry.register(
            file = current,
            targetResourceId = 5L,
            targetParentPath = "smb://host/share",
            intendedName = "fail.jpg",
            kind = StagedKind.DRAWING,
            location = LocalStagingRegistry.Location.NETWORK_STAGED,
        )
        coEvery { fileOperationUseCase.execute(any()) } returns FileOperationResult.Failure("network down")

        val outcome = useCase(current, intendedName = "fail.jpg", imageBytes = bytes, keepEditableCopy = false).getOrThrow()

        assertTrue(outcome.isLocalSaveOnly)
        assertTrue(outcome.remoteFailureMessage!!.contains("network down"))
        assertTrue(stagingRegistry.snapshot().any { it.localFile.absolutePath == current.absolutePath })
    }

    @Test
    fun `network staged drawing takes a free name when the remote one is taken`() = runTest {
        val current = seedStagedNetworkDrawing("drawing_session_4", "taken.png", uploadedName = null)
        coEvery { fileOperationUseCase.execute(any()) } returnsMany listOf(
            FileOperationResult.Success(0, FileOperation.Delete(emptyList()), skippedCount = 1),
            FileOperationResult.Success(1, FileOperation.Delete(emptyList())),
        )

        val outcome = useCase(current, intendedName = "taken.png", imageBytes = bytes, keepEditableCopy = true)
            .getOrThrow()

        assertEquals("taken (2).png", outcome.finalName)
        assertTrue(outcome.renamedDueToConflict)
        assertEquals("taken (2).png", stagingRegistry.snapshot().single().uploadedName)
    }

    @Test
    fun `a second save replaces the file this session uploaded`() = runTest {
        val current = seedStagedNetworkDrawing("drawing_session_5", "mine.png", uploadedName = "mine.png")
        val operation = slot<FileOperation>()
        coEvery { fileOperationUseCase.execute(capture(operation)) } returns
            FileOperationResult.Success(1, FileOperation.Delete(emptyList()))

        useCase(current, intendedName = "mine.png", imageBytes = bytes, keepEditableCopy = false).getOrThrow()

        assertTrue((operation.captured as FileOperation.Copy).overwrite)
    }

    private fun seedStagedNetworkDrawing(session: String, name: String, uploadedName: String?): File {
        val current = File(tempFolder.newFolder(session), name).apply { writeBytes(byteArrayOf(9)) }
        resourceRepository.setResources(listOf(createMediaResource(id = 6L)))
        stagingRegistry.register(
            file = current,
            targetResourceId = 6L,
            targetParentPath = "smb://host/share",
            intendedName = name,
            kind = StagedKind.DRAWING,
            location = LocalStagingRegistry.Location.NETWORK_STAGED,
            uploadedName = uploadedName,
        )
        return current
    }

    @Test
    fun `blank name fails validation`() = runTest {
        val current = seedLocalFile("x.jpg")

        val result = useCase(current, intendedName = "   ", imageBytes = bytes, keepEditableCopy = false)

        assertTrue(result.isFailure)
    }

    @Test
    fun `forbidden characters in name fail validation`() = runTest {
        val current = seedLocalFile("x.jpg")

        val result = useCase(current, intendedName = "bad/name.jpg", imageBytes = bytes, keepEditableCopy = false)

        assertTrue(result.isFailure)
    }

    @Test
    fun `extensionless name inherits fallback extension from current file`() = runTest {
        val current = seedLocalFile("orig.png")

        val outcome = useCase(current, intendedName = "fresh", imageBytes = bytes, keepEditableCopy = false).getOrThrow()

        assertEquals("fresh.png", outcome.finalName)
    }
}
