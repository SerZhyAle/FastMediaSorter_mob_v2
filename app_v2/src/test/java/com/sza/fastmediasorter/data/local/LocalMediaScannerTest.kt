package com.sza.fastmediasorter.data.local

import android.content.Context
import com.sza.fastmediasorter.domain.model.FolderUnavailableException
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.repository.MediaStoreRepository
import com.sza.fastmediasorter.domain.usecase.SizeFilter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LocalMediaScannerTest {

    private val context: Context = mockk(relaxed = true)
    private val mediaStoreRepository: MediaStoreRepository = mockk()

    private val scanner = LocalMediaScanner(
        context = context,
        mediaStoreRepository = mediaStoreRepository
    )

    @Test
    fun `scanFolder should use recent branch for virtual path and filter hidden files`() = runTest {
        val supportedTypes = setOf(MediaType.IMAGE)
        val recentVisible = MediaFile(
            name = "photo.jpg",
            path = "/storage/emulated/0/DCIM/photo.jpg",
            type = MediaType.IMAGE,
            size = 1024L,
            createdDate = 1700000000000L
        )
        val recentHidden = MediaFile(
            name = ".hidden.jpg",
            path = "/storage/emulated/0/DCIM/.hidden.jpg",
            type = MediaType.IMAGE,
            size = 2048L,
            createdDate = 1700000001000L
        )

        coEvery {
            mediaStoreRepository.getRecentFiles(limit = 1000, allowedTypes = supportedTypes)
        } returns listOf(recentVisible, recentHidden)

        val result = scanner.scanFolder(
            path = LocalMediaScanner.VIRTUAL_PATH_RECENT,
            supportedTypes = supportedTypes,
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false,
            onProgress = null
        )

        assertEquals(1, result.size)
        assertEquals(recentVisible.path, result.first().path)

        coVerify(exactly = 1) {
            mediaStoreRepository.getRecentFiles(limit = 1000, allowedTypes = supportedTypes)
        }
        coVerify(exactly = 0) {
            mediaStoreRepository.getFilesInFolder(any(), any(), any(), any())
        }
    }

    @Test
    fun `scanFolder recent rethrows CancellationException instead of swallowing into empty list`() = runTest {
        // S0373: a coroutine cancellation while scanning the recent virtual resource must propagate,
        // not be caught by the generic catch and reported as a hard scan failure (empty list).
        val supportedTypes = setOf(MediaType.IMAGE)

        coEvery {
            mediaStoreRepository.getRecentFiles(limit = 1000, allowedTypes = supportedTypes)
        } throws CancellationException("scan cancelled")

        var propagated = false
        try {
            scanner.scanFolder(
                path = LocalMediaScanner.VIRTUAL_PATH_RECENT,
                supportedTypes = supportedTypes,
                sizeFilter = null,
                credentialsId = null,
                scanSubdirectories = false,
                showHiddenFiles = false,
                onProgress = null
            )
        } catch (e: CancellationException) {
            propagated = true
        }

        assertTrue(
            "CancellationException must be rethrown, not swallowed into an empty result list",
            propagated
        )
    }

    @Test
    fun `scanFolder folder branch rethrows CancellationException instead of escalating to legacy walk`() = runTest {
        // S1890: a cancelled MediaStore query used to be caught by the generic catch, logged as
        // "MediaStore scan failed" and answered with a full File API walk of the whole folder - the
        // most expensive path in the scanner, started for a result already cancelled.
        val supportedTypes = setOf(MediaType.IMAGE)

        coEvery {
            mediaStoreRepository.getFilesInFolder(any(), any(), any(), any())
        } throws CancellationException("scan cancelled")

        var propagated = false
        try {
            scanner.scanFolder(
                path = "/storage/emulated/0/Pictures",
                supportedTypes = supportedTypes,
                sizeFilter = null,
                credentialsId = null,
                scanSubdirectories = false,
                showHiddenFiles = false,
                onProgress = null
            )
        } catch (e: CancellationException) {
            propagated = true
        }

        assertTrue(
            "CancellationException must be rethrown, not turned into a legacy folder walk",
            propagated
        )
    }

    @Test
    fun `scanFolder folder branch still falls back to legacy walk on a real MediaStore failure`() = runTest {
        // The guard above must not disable the fallback itself: a genuine MediaStore failure still
        // has to degrade to the File API rather than propagate to the caller.
        val supportedTypes = setOf(MediaType.IMAGE)

        coEvery {
            mediaStoreRepository.getFilesInFolder(any(), any(), any(), any())
        } throws IllegalStateException("MediaStore unavailable")

        val emptyFolder = kotlin.io.path.createTempDirectory("fms-scan").toFile().apply { deleteOnExit() }

        val result = scanner.scanFolder(
            path = emptyFolder.absolutePath,
            supportedTypes = supportedTypes,
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false,
            onProgress = null
        )

        // The folder is empty, so the legacy walk finds nothing - the point is that it ran and
        // returned instead of throwing.
        assertTrue("A real failure must degrade to the legacy walk, not propagate", result.isEmpty())
    }

    @Test(expected = FolderUnavailableException::class)
    fun `scanFolder reports a missing folder instead of an empty one`() = runTest {
        coEvery {
            mediaStoreRepository.getFilesInFolder(any(), any(), any(), any())
        } returns emptyList()

        scanner.scanFolder(
            path = "/storage/emulated/0/DefinitelyMissingFolderForTest",
            supportedTypes = setOf(MediaType.IMAGE),
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false,
            onProgress = null
        )
    }

    // ==================== Unmeasured MediaStore rows ====================

    @Test
    fun `scanFolder folder branch completes a zero size MediaStore row from the file on disk`() = runTest {
        // S4727: MediaStore answers SIZE = 0 for a row its scanner has not measured yet, and the row
        // then rendered "-" until the refresh re-registered the file.
        val supportedTypes = setOf(MediaType.TEXT)
        val onDisk = File.createTempFile("s4727", ".txt").apply { writeText("12345") }
        try {
            val unmeasured = MediaFile(
                name = onDisk.name,
                path = onDisk.absolutePath,
                type = MediaType.TEXT,
                size = 0L,
                createdDate = 1700000000000L
            )
            coEvery {
                mediaStoreRepository.getFilesInFolder(any(), any(), any(), any())
            } returns listOf(unmeasured)

            val result = scanner.scanFolder(
                path = requireNotNull(onDisk.parent),
                supportedTypes = supportedTypes,
                sizeFilter = null,
                credentialsId = null,
                scanSubdirectories = false,
                showHiddenFiles = false,
                onProgress = null
            )

            assertEquals(1, result.size)
            assertEquals(5L, result.first().size)
        } finally {
            onDisk.delete()
        }
    }

    @Test
    fun `getFileCount counts exactly the rows scanFolder lists`() = runTest {
        // The resource card shows the count and the browser header shows the list size.
        val root = kotlin.io.path.createTempDirectory("fms-count-parity").toFile()
        val unmeasured = File(root, "unmeasured.jpg").apply { writeText("abc") }
        val measured = File(root, "measured.jpg").apply { writeText("abcdef") }
        try {
            val rows = listOf(
                unmeasured to 0L,
                measured to 6L,
                File(root, "deleted.jpg") to 6L
            ).map { (file, size) ->
                MediaFile(
                    name = file.name,
                    path = file.absolutePath,
                    type = MediaType.IMAGE,
                    size = size,
                    createdDate = 1700000000000L
                )
            }
            coEvery {
                mediaStoreRepository.getFilesInFolder(any(), any(), any(), any())
            } returns rows
            val sizeFilter = SizeFilter(
                imageSizeMin = 1L,
                imageSizeMax = 100L,
                videoSizeMin = 0L,
                videoSizeMax = 100L,
                audioSizeMin = 0L,
                audioSizeMax = 100L
            )

            val listed = scanner.scanFolder(
                path = root.absolutePath,
                supportedTypes = setOf(MediaType.IMAGE),
                sizeFilter = sizeFilter,
                credentialsId = null,
                scanSubdirectories = false,
                showHiddenFiles = false,
                onProgress = null
            )
            val count = scanner.getFileCount(
                path = root.absolutePath,
                supportedTypes = setOf(MediaType.IMAGE),
                sizeFilter = sizeFilter,
                credentialsId = null,
                scanSubdirectories = false,
                showHiddenFiles = false
            )

            assertEquals(2, listed.size)
            assertEquals(listed.size, count)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `scanFolder folder branch drops directory rows from MediaStore`() = runTest {
        val root = kotlin.io.path.createTempDirectory("fms-6037-scan").toFile()
        val subDir = File(root, "grid_names").apply { mkdirs() }
        val realFile = File(subDir, "note.txt").apply { writeText("ok") }
        try {
            val dirAsText = MediaFile(
                name = subDir.name,
                path = subDir.absolutePath,
                type = MediaType.TEXT,
                size = 0L,
                createdDate = 1700000000000L
            )
            val fileItem = MediaFile(
                name = realFile.name,
                path = realFile.absolutePath,
                type = MediaType.TEXT,
                size = 2L,
                createdDate = 1700000000000L
            )
            coEvery {
                mediaStoreRepository.getFilesInFolder(any(), any(), any(), any())
            } returns listOf(dirAsText, fileItem)

            val result = scanner.scanFolder(
                path = root.absolutePath,
                supportedTypes = MediaType.entries.toSet(),
                sizeFilter = null,
                credentialsId = null,
                scanSubdirectories = true,
                showHiddenFiles = false,
                onProgress = null
            )

            assertEquals(listOf(realFile.absolutePath), result.map { it.path })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `scanFolder recent branch completes a zero size row only when the file exists`() = runTest {
        val supportedTypes = setOf(MediaType.TEXT)
        val onDisk = File.createTempFile("s4727", ".txt").apply { writeText("123") }
        try {
            val present = MediaFile(
                name = onDisk.name,
                path = onDisk.absolutePath,
                type = MediaType.TEXT,
                size = 0L,
                createdDate = 1700000000000L
            )
            val missing = MediaFile(
                name = "gone.txt",
                path = "/storage/emulated/0/DefinitelyMissingFolderForTest/gone.txt",
                type = MediaType.TEXT,
                size = 0L,
                createdDate = 1700000000000L
            )
            coEvery {
                mediaStoreRepository.getRecentFiles(limit = 1000, allowedTypes = supportedTypes)
            } returns listOf(present, missing)

            val result = scanner.scanFolder(
                path = LocalMediaScanner.VIRTUAL_PATH_RECENT,
                supportedTypes = supportedTypes,
                sizeFilter = null,
                credentialsId = null,
                scanSubdirectories = false,
                showHiddenFiles = false,
                onProgress = null
            )

            assertEquals(3L, result.first { it.path == present.path }.size)
            assertEquals(0L, result.first { it.path == missing.path }.size)
        } finally {
            onDisk.delete()
        }
    }

    // ==================== Virtual Aggregate Paths ====================

    private fun makeAudioFile(name: String) = MediaFile(
        name = name,
        path = "/storage/emulated/0/Music/$name",
        type = MediaType.AUDIO,
        size = 5_000_000L,
        createdDate = 1700000000000L
    )

    private fun makeVideoFile(name: String) = MediaFile(
        name = name,
        path = "/storage/emulated/0/Video/$name",
        type = MediaType.VIDEO,
        size = 50_000_000L,
        createdDate = 1700000000000L
    )

    private fun makeDocFile(name: String, type: MediaType = MediaType.PDF) = MediaFile(
        name = name,
        path = "/storage/emulated/0/Documents/$name",
        type = type,
        size = 100_000L,
        createdDate = 1700000000000L
    )

    private fun makeMediaFile(name: String, type: MediaType) = MediaFile(
        name = name,
        path = "/storage/emulated/0/Media/$name",
        type = type,
        size = 1_000_000L,
        createdDate = 1700000000000L
    )

    @Test
    fun `scanFolder virtual all_audio calls getAllFilesByTypes with AUDIO`() = runTest {
        val audioFiles = listOf(makeAudioFile("song1.mp3"), makeAudioFile("song2.flac"))

        coEvery {
            mediaStoreRepository.getAllFilesByTypes(
                allowedTypes = setOf(MediaType.AUDIO),
                limit = 10_000,
                showHiddenFiles = false
            )
        } returns audioFiles

        val result = scanner.scanFolder(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_AUDIO,
            supportedTypes = setOf(MediaType.AUDIO),
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false,
            onProgress = null
        )

        assertEquals(2, result.size)
        coVerify(exactly = 1) {
            mediaStoreRepository.getAllFilesByTypes(
                allowedTypes = setOf(MediaType.AUDIO),
                limit = 10_000,
                showHiddenFiles = false
            )
        }
    }

    @Test
    fun `scanFolder virtual all_video calls getAllFilesByTypes with VIDEO`() = runTest {
        val videoFiles = listOf(makeVideoFile("clip.mp4"))

        coEvery {
            mediaStoreRepository.getAllFilesByTypes(
                allowedTypes = setOf(MediaType.VIDEO),
                limit = 10_000,
                showHiddenFiles = false
            )
        } returns videoFiles

        val result = scanner.scanFolder(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_VIDEO,
            supportedTypes = setOf(MediaType.VIDEO),
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false,
            onProgress = null
        )

        assertEquals(1, result.size)
        assertEquals("clip.mp4", result.first().name)
    }

    @Test
    fun `scanFolder virtual all_docs uses document types from supportedTypes`() = runTest {
        val docs = listOf(makeDocFile("report.pdf", MediaType.PDF), makeDocFile("notes.txt", MediaType.TEXT))

        coEvery {
            mediaStoreRepository.getAllFilesByTypes(
                allowedTypes = setOf(MediaType.PDF, MediaType.TEXT),
                limit = 10_000,
                showHiddenFiles = false
            )
        } returns docs

        val result = scanner.scanFolder(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_DOCS,
            supportedTypes = setOf(MediaType.IMAGE, MediaType.PDF, MediaType.TEXT),
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false,
            onProgress = null
        )

        assertEquals(2, result.size)
    }

    @Test
    fun `scanFolder virtual all_docs returns empty when no doc types in supportedTypes`() = runTest {
        val result = scanner.scanFolder(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_DOCS,
            supportedTypes = setOf(MediaType.IMAGE, MediaType.VIDEO),
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false,
            onProgress = null
        )

        assertEquals(0, result.size)
    }

    @Test
    fun `scanFolder virtual all_images calls getAllFilesByTypes with IMAGE and GIF`() = runTest {
        val images = listOf(
            makeMediaFile("photo.jpg", MediaType.IMAGE),
            makeMediaFile("anim.gif", MediaType.GIF)
        )

        coEvery {
            mediaStoreRepository.getAllFilesByTypes(
                allowedTypes = setOf(MediaType.IMAGE, MediaType.GIF),
                limit = 10_000,
                showHiddenFiles = false
            )
        } returns images

        val result = scanner.scanFolder(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES,
            supportedTypes = setOf(MediaType.IMAGE, MediaType.GIF, MediaType.VIDEO),
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false,
            onProgress = null
        )

        assertEquals(2, result.size)
        assertEquals("photo.jpg", result[0].name)
        assertEquals("anim.gif", result[1].name)
    }

    @Test
    fun `scanFolder virtual all_images returns empty when no image types in supportedTypes`() = runTest {
        val result = scanner.scanFolder(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES,
            supportedTypes = setOf(MediaType.VIDEO, MediaType.AUDIO),
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false,
            onProgress = null
        )

        assertEquals(0, result.size)
    }

    @Test
    fun `getFileCount for virtual all_images returns correct count`() = runTest {
        coEvery {
            mediaStoreRepository.countAllFilesByTypes(
                allowedTypes = setOf(MediaType.IMAGE, MediaType.GIF),
                limit = 10_000,
                showHiddenFiles = false,
                sizeFilter = null
            )
        } returns 42

        val count = scanner.getFileCount(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES,
            supportedTypes = setOf(MediaType.IMAGE, MediaType.GIF),
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false
        )

        assertEquals(42, count)
    }

    @Test
    fun `getFileCount for virtual all_audio returns correct count`() = runTest {
        coEvery {
            mediaStoreRepository.countAllFilesByTypes(
                allowedTypes = setOf(MediaType.AUDIO),
                limit = 10_000,
                showHiddenFiles = false,
                sizeFilter = null
            )
        } returns 3

        val count = scanner.getFileCount(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_AUDIO,
            supportedTypes = setOf(MediaType.AUDIO),
            sizeFilter = null,
            credentialsId = null,
            scanSubdirectories = false,
            showHiddenFiles = false
        )

        assertEquals(3, count)

        coVerify(exactly = 1) {
            mediaStoreRepository.countAllFilesByTypes(
                allowedTypes = setOf(MediaType.AUDIO),
                limit = 10_000,
                showHiddenFiles = false,
                sizeFilter = null
            )
        }
    }

    @Test
    fun `isWritable returns false for virtual all_audio`() = runTest {
        val result = scanner.isWritable(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_AUDIO,
            credentialsId = null
        )
        assertFalse(result)
    }

    @Test
    fun `isWritable returns false for virtual all_video`() = runTest {
        val result = scanner.isWritable(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_VIDEO,
            credentialsId = null
        )
        assertFalse(result)
    }

    @Test
    fun `isWritable returns false for virtual all_docs`() = runTest {
        val result = scanner.isWritable(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_DOCS,
            credentialsId = null
        )
        assertFalse(result)
    }

    @Test
    fun `isWritable returns false for virtual all_images`() = runTest {
        val result = scanner.isWritable(
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES,
            credentialsId = null
        )
        assertFalse(result)
    }
}
