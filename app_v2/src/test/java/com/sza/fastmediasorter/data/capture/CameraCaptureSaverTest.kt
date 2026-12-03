package com.sza.fastmediasorter.data.capture

import android.os.Environment
import com.sza.fastmediasorter.core.clipboard.ImageClipboardWriter
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationCategory
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationClassifier
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.local.LocalSink
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SaveFallbackReason
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.testing.fakes.FakeSettingsRepository
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executors

/**
 * Routing tests for [CameraCaptureSaver] (S0369 + S0465 + S0522): the three save destinations,
 * the failed-upload local fallback, and the temp-file cleanup contract. Robolectric supplies a
 * real [android.content.Context] and a writable external storage root so local and DCIM copies
 * can be asserted on disk.
 *
 * S0465: the saver now writes through [LocalDestinationWriter]. The production writer routes public
 * collections through MediaStore (no physical file under Robolectric), so the on-disk routing
 * assertions use a filesystem-backed fake that reconstructs the absolute path for both categories -
 * exactly the legacy/pre-Q write path - keeping the routing assertions meaningful.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraCaptureSaverTest {

    private val context = RuntimeEnvironment.getApplication()
    private val noOpStatsSink = object : StatsSink {
        override fun record(event: StatsEvent) {}
        override suspend fun flushNow() {}
    }

    private val fileWriter = FilesystemWriter()

    // The destination folder holds nothing unless a test says otherwise.
    private val transfer = mockk<UnifiedFileOperationHandler> {
        coEvery { findFreeName(any(), any()) } coAnswers { Result.success(secondArg<String>()) }
    }

    // S0469 added settingsRepository + imageClipboardWriter. The fake repo keeps the default
    // cameraCaptureCopyToClipboard=false, so the clipboard branch is inert and these routing tests
    // stay focused on the three save destinations.
    private val saver = CameraCaptureSaver(
        context,
        LocalCaptureDestinationWriter(
            context,
            LocalDestinationClassifier(),
            fileWriter,
        ),
        noOpStatsSink,
        FakeSettingsRepository(),
        ImageClipboardWriter(context),
        transfer,
    )

    @Test
    fun `network upload runs under the name the destination folder has free`() = runTest {
        coEvery { transfer.findFreeName("smb://host/share", "photo.jpg") } returns Result.success("photo (2).jpg")
        val target = CameraCaptureTarget.Resource(1L, "NAS", "smb://host/share", ResourceType.SMB)
        var sentName: String? = null

        val result = saver.save(newTempFile(), "photo.jpg", target) { _, name, _ ->
            sentName = name
            true
        } as SaveResult.Success

        assertEquals("photo (2).jpg", sentName)
        assertEquals("photo (2).jpg", result.savedName)
        assertEquals("smb://host/share/photo (2).jpg", result.savedPath)
    }

    @Test
    fun `network folder that cannot answer is not written to`() = runTest {
        coEvery { transfer.findFreeName(any(), any()) } returns Result.failure(IOException("offline"))
        val target = CameraCaptureTarget.Resource(1L, "NAS", "smb://host/share", ResourceType.SMB)
        var uploads = 0

        val result = saver.save(newTempFile(), "unasked.jpg", target) { _, _, _ ->
            uploads++
            true
        } as SaveResult.Success

        assertEquals(0, uploads)
        assertEquals(SaveFallbackReason.ResourceWriteFailed, result.fallbackReason)
    }

    /** Writes both public and non-public categories straight to disk so routing can be asserted. */
    private class FilesystemWriter : LocalDestinationWriter {
        /** Folders that answer with a failed write, the way an unwritable folder does. */
        val refused = mutableSetOf<String>()

        /** Folders whose write throws, the way the media store refuses an insert. */
        val throwing = mutableSetOf<String>()

        override suspend fun open(
            destination: LocalDestinationCategory,
            overwrite: Boolean,
        ): Result<LocalSink> {
            val file = when (destination) {
                is LocalDestinationCategory.NonPublic -> File(destination.absolutePath)
                is LocalDestinationCategory.PublicCollection -> File(
                    File(Environment.getExternalStorageDirectory(), destination.relativePath.trim('/')),
                    destination.displayName,
                )
            }
            val path = file.absolutePath.replace('\\', '/')
            if (throwing.any { path.contains(it) }) throw SecurityException("insert refused: $path")
            if (refused.any { path.contains(it) }) return Result.failure(IOException("refused: $path"))
            file.parentFile?.mkdirs()
            return Result.success(FilesystemSink(file))
        }

        private class FilesystemSink(private val file: File) : LocalSink {
            override val outputStream: OutputStream = file.outputStream()
            override suspend fun commit(): Result<String> {
                outputStream.close()
                return Result.success(file.absolutePath)
            }
            override suspend fun abort() {
                outputStream.close()
                file.delete()
            }
        }
    }

    private fun newTempFile(content: String = "jpeg-bytes"): File =
        File.createTempFile("cap_test_", ".jpg").apply { writeText(content) }

    @Test
    fun `local resource saves under resource root and deletes temp`() = runTest {
        val temp = newTempFile()
        val root = File(context.cacheDir, "local_root_${System.nanoTime()}").apply { mkdirs() }
        val target = CameraCaptureTarget.Resource(
            id = 1L,
            name = "Local",
            path = root.absolutePath,
            type = ResourceType.LOCAL,
        )

        val result = saver.save(temp, "photo.jpg", target) { _, _, _ -> error("upload must not run for LOCAL") }

        assertTrue(result is SaveResult.Success)
        val saved = File(root, "photo.jpg")
        assertTrue("expected file at ${saved.absolutePath}", saved.exists())
        assertEquals(saved.absolutePath, (result as SaveResult.Success).savedPath)
        assertFalse("temp file must be deleted", temp.exists())
    }

    @Test
    fun `camera-folder pseudo-target routes to DCIM Camera`() = runTest {
        val temp = newTempFile()

        val result = saver.save(temp, "shot.jpg", CameraCaptureTarget.CameraFolder) { _, _, _ ->
            error("upload must not run for camera folder")
        }

        assertTrue(result is SaveResult.Success)
        val savedPath = (result as SaveResult.Success).savedPath
        assertTrue(
            "expected DCIM/Camera path, got $savedPath",
            savedPath.replace('\\', '/').endsWith("/DCIM/Camera/shot.jpg")
        )
        assertTrue("expected saved file on disk", File(savedPath).exists())
        assertFalse(temp.exists())
    }

    @Test
    fun `virtual resource path also routes to DCIM Camera without upload`() = runTest {
        val temp = newTempFile()
        val target = CameraCaptureTarget.Resource(
            id = 2L,
            name = "Camera Photos",
            path = "virtual://camera_photos",
            type = ResourceType.LOCAL,
        )

        val result = saver.save(temp, "v.jpg", target) { _, _, _ -> error("upload must not run for virtual path") }

        assertTrue(result is SaveResult.Success)
        assertTrue((result as SaveResult.Success).savedPath.replace('\\', '/').endsWith("/DCIM/Camera/v.jpg"))
    }

    @Test
    fun `network resource delegates to upload strategy`() = runTest {
        val temp = newTempFile()
        var uploadedName: String? = null
        var uploadedResource: CameraCaptureTarget.Resource? = null
        val target = CameraCaptureTarget.Resource(
            id = 3L,
            name = "NAS",
            path = "smb://host/share",
            type = ResourceType.SMB,
        )

        val result = saver.save(temp, "net.jpg", target) { _, name, res ->
            uploadedName = name
            uploadedResource = res
            true
        }

        assertTrue(result is SaveResult.Success)
        assertEquals("net.jpg", uploadedName)
        assertEquals(target, uploadedResource)
        // Saved path for a network target is the remote root joined with the file name.
        assertEquals("smb://host/share/net.jpg", (result as SaveResult.Success).savedPath)
        assertFalse(temp.exists())
    }

    // No document provider answers this tree, so the SAF write is refused.
    @Test
    fun `refusing SAF folder hands over to the camera folder without upload`() = runTest {
        val temp = newTempFile()
        val target = CameraCaptureTarget.Resource(
            id = 6L,
            name = "SAF",
            path = "content://provider/tree/primary%3AMovies",
            type = ResourceType.LOCAL,
        )

        val result = saver.save(temp, "saf.jpg", target) { _, _, _ ->
            error("upload must not run for a local SAF resource")
        }

        assertLandedInCamera(result as SaveResult.Success, "saf.jpg")
        assertFalse(temp.exists())
    }

    @Test
    fun `refusing local folder hands over to the camera folder`() = runTest {
        val temp = newTempFile()
        fileWriter.refused += LOCKED_ROOT

        val result = saver.save(temp, "locked.jpg", lockedFolderTarget()) { _, _, _ -> false }

        assertLandedInCamera(result as SaveResult.Success, "locked.jpg")
        assertFalse(temp.exists())
    }

    @Test
    fun `local folder that throws on write hands over to the camera folder`() = runTest {
        val temp = newTempFile()
        fileWriter.throwing += LOCKED_ROOT

        val result = saver.save(temp, "revoked.jpg", lockedFolderTarget()) { _, _, _ -> false }

        assertLandedInCamera(result as SaveResult.Success, "revoked.jpg")
        assertFalse(temp.exists())
    }

    @Test
    fun `refusing local folder and camera folder land in Download`() = runTest {
        val temp = newTempFile()
        fileWriter.refused += listOf(LOCKED_ROOT, CAMERA_PATH)

        val result = saver.save(temp, "chain.jpg", lockedFolderTarget()) { _, _, _ -> false }

        assertLandedInDownload(result as SaveResult.Success, "chain.jpg")
    }

    @Test
    fun `capture refused by the local folder and both default folders stays on disk`() = runTest {
        val temp = newTempFile()
        fileWriter.refused += listOf(LOCKED_ROOT, CAMERA_PATH, DOWNLOAD_PATH)

        val result = saver.save(temp, "nowhere.jpg", lockedFolderTarget()) { _, _, _ -> false }

        assertEquals(SaveResult.Failure.Generic, result)
        assertTrue("the only copy must survive", temp.exists())
    }

    private fun lockedFolderTarget() = CameraCaptureTarget.Resource(
        id = 11L,
        name = "Locked",
        path = File(context.cacheDir, LOCKED_ROOT).absolutePath,
        type = ResourceType.LOCAL,
    )

    private fun assertLandedInCamera(success: SaveResult.Success, name: String) {
        assertEquals(SaveFallbackReason.ResourceWriteFailed, success.fallbackReason)
        assertEquals(CaptureDestinationPolicy.CAMERA_FOLDER_LABEL, success.fallbackFolderLabel)
        assertTrue(
            "expected DCIM/Camera fallback path, got ${success.savedPath}",
            success.savedPath.replace('\\', '/').endsWith("$CAMERA_PATH$name"),
        )
        assertTrue("expected fallback file on disk", File(success.savedPath).exists())
    }

    @Test
    fun `failed upload falls back to local save with fallbackReason and deletes temp`() = runTest {
        val temp = newTempFile()
        val target = CameraCaptureTarget.Resource(
            id = 4L,
            name = "FTP",
            path = "ftp://host/dir",
            type = ResourceType.FTP,
        )

        val result = saver.save(temp, "fail.jpg", target) { _, _, _ -> false }

        // S0522 contract: a refused upload must not drop the capture - the saver redirects it to
        // the local default folder and reports Success with the redirect reason, which the caller
        // (BrowseCameraCaptureManager -> SaveFallbackNotifier) turns into a user notification.
        assertTrue(result is SaveResult.Success)
        val success = result as SaveResult.Success
        assertEquals(SaveFallbackReason.ResourceWriteFailed, success.fallbackReason)
        assertEquals(CaptureDestinationPolicy.CAMERA_FOLDER_LABEL, success.fallbackFolderLabel)
        assertTrue(
            "expected DCIM/Camera fallback path, got ${success.savedPath}",
            success.savedPath.replace('\\', '/').endsWith("/DCIM/Camera/fail.jpg"),
        )
        assertTrue("expected fallback file on disk", File(success.savedPath).exists())
        assertFalse(temp.exists())
    }

    @Test
    fun `refused camera folder saves to Download and names it`() = runTest {
        val temp = newTempFile()
        fileWriter.refused += CAMERA_PATH

        val result = saver.save(temp, "dl.jpg", CameraCaptureTarget.CameraFolder) { _, _, _ ->
            error("upload must not run for camera folder")
        }

        assertLandedInDownload(result as SaveResult.Success, "dl.jpg")
        assertFalse(temp.exists())
    }

    @Test
    fun `camera folder that throws on write still reaches Download`() = runTest {
        val temp = newTempFile()
        fileWriter.throwing += CAMERA_PATH

        val result = saver.save(temp, "thrown.jpg", CameraCaptureTarget.CameraFolder) { _, _, _ -> false }

        assertLandedInDownload(result as SaveResult.Success, "thrown.jpg")
    }

    @Test
    fun `failed upload with a refused camera folder lands in Download`() = runTest {
        val temp = newTempFile()
        fileWriter.refused += CAMERA_PATH
        val target = CameraCaptureTarget.Resource(
            id = 10L,
            name = "FTP",
            path = "ftp://host/dir",
            type = ResourceType.FTP,
        )

        val result = saver.save(temp, "both.jpg", target) { _, _, _ -> false }

        assertLandedInDownload(result as SaveResult.Success, "both.jpg")
    }

    @Test
    fun `capture that no default folder takes stays on disk`() = runTest {
        val temp = newTempFile()
        fileWriter.refused += listOf(CAMERA_PATH, DOWNLOAD_PATH)

        val result = saver.save(temp, "lost.jpg", CameraCaptureTarget.CameraFolder) { _, _, _ -> false }

        assertEquals(SaveResult.Failure.Generic, result)
        assertTrue("the only copy must survive", temp.exists())
    }

    private fun assertLandedInDownload(success: SaveResult.Success, name: String) {
        assertEquals(SaveFallbackReason.ResourceWriteFailed, success.fallbackReason)
        assertEquals(CaptureDestinationPolicy.DOWNLOADS_FOLDER_LABEL, success.fallbackFolderLabel)
        assertTrue(
            "expected Download fallback path, got ${success.savedPath}",
            success.savedPath.replace('\\', '/').endsWith("$DOWNLOAD_PATH$name"),
        )
        assertTrue("expected fallback file on disk", File(success.savedPath).exists())
    }

    @Test
    fun `failed video upload falls back to the camera folder`() = runTest {
        val temp = newTempFile()
        val target = CameraCaptureTarget.Resource(
            id = 9L,
            name = "FTP",
            path = "ftp://host/dir",
            type = ResourceType.FTP,
        )

        val result = saver.save(temp, "fail.mp4", target) { _, _, _ -> false }

        assertTrue(result is SaveResult.Success)
        val success = result as SaveResult.Success
        assertEquals(SaveFallbackReason.ResourceWriteFailed, success.fallbackReason)
        assertTrue(
            "expected DCIM/Camera fallback path, got ${success.savedPath}",
            success.savedPath.replace('\\', '/').endsWith("/DCIM/Camera/fail.mp4"),
        )
    }

    /**
     * S3916: leaving Browse mid-upload cancels the host scope. The transfer strategies swallow that
     * cancellation and return false, so the saver's local fallback is where it surfaces; the capture
     * must still land in the local fallback folder instead of being deleted with the temp file.
     */
    @Test
    fun `cancellation during upload rescues the capture locally`() = runTest {
        val temp = newTempFile()
        val target = CameraCaptureTarget.Resource(
            id = 8L,
            name = "NAS",
            path = "smb://host/share",
            type = ResourceType.SMB,
        )
        val name = "cancel_${System.nanoTime()}.jpg"
        lateinit var job: Job
        job = launch {
            saver.save(temp, name, target) { _, _, _ ->
                job.cancel()
                false
            }
        }
        job.join()

        assertTrue("the save job must end cancelled", job.isCancelled)
        val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        val rescued = File(File(dcim, "Camera"), name)
        assertTrue("expected rescued capture at ${rescued.absolutePath}", rescued.exists())
        assertFalse("temp file is deleted once the rescue copy exists", temp.exists())
    }

    @Test
    fun `upload throwing IOException hands over to the camera folder`() = runTest {
        val temp = newTempFile()

        val result = saver.save(temp, "io.jpg", sftpTarget()) { _, _, _ -> throw IOException("boom") }

        assertLandedInCamera(result as SaveResult.Success, "io.jpg")
        assertFalse(temp.exists())
    }

    @Test
    fun `upload throwing a runtime error hands over to the camera folder`() = runTest {
        val temp = newTempFile()

        val result = saver.save(temp, "rt.jpg", sftpTarget()) { _, _, _ -> throw UnsupportedOperationException() }

        assertLandedInCamera(result as SaveResult.Success, "rt.jpg")
        assertFalse(temp.exists())
    }

    private fun sftpTarget() = CameraCaptureTarget.Resource(
        id = 5L,
        name = "SFTP",
        path = "sftp://host/dir",
        type = ResourceType.SFTP,
    )

    /**
     * S1573: the saver must own its dispatcher instead of inheriting the caller's. Every production
     * entry point reaches it from `lifecycleScope.launch`, i.e. Dispatchers.Main.immediate, so a
     * suspend body without its own `withContext` put the settings read, the media-scanner broadcast,
     * the network upload and the temp-file delete on the main thread - the last of those is what
     * StrictMode reported. The upload strategy runs inside that outer body, which makes it the
     * honest place to observe the dispatcher from: the leaf writers already switch to IO themselves
     * and would pass this assertion even with the defect present.
     */
    @Test
    fun `save body leaves the caller thread`() = runTest {
        val temp = newTempFile()
        val target = CameraCaptureTarget.Resource(
            id = 7L,
            name = "NAS",
            path = "smb://host/share",
            type = ResourceType.SMB,
        )
        var bodyThread: String? = null
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, CALLER_THREAD_NAME) }
        val callerDispatcher = executor.asCoroutineDispatcher()

        try {
            withContext(callerDispatcher) {
                saver.save(temp, "thread.jpg", target) { _, _, _ ->
                    bodyThread = Thread.currentThread().name
                    true
                }
            }
        } finally {
            callerDispatcher.close()
        }

        assertNotNull("the upload strategy must have run", bodyThread)
        assertNotEquals("saver body must not run on the caller thread", CALLER_THREAD_NAME, bodyThread)
    }

    private companion object {
        const val CALLER_THREAD_NAME = "s1573-caller"
        const val CAMERA_PATH = "/DCIM/Camera/"
        const val DOWNLOAD_PATH = "/Download/"
        const val LOCKED_ROOT = "s5187-locked-root"
    }
}
