package com.sza.fastmediasorter.data.capture

import android.os.Environment
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationCategory
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationClassifier
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.local.LocalSink
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SaveFallbackReason
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.testing.fakes.FakeResourceRepository
import com.sza.fastmediasorter.testing.fakes.FakeSettingsRepository
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * S3916: [MicRecordingSaver] must never lose a recording - neither on a refused upload (S0522) nor
 * when the host scope is cancelled mid-upload, where the transfer strategies swallow the cancellation
 * and the local fallback's own `withContext` is what throws it. S5192: every refused destination
 * hands over to the next folder, Download last, and the result reports the redirect.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MicRecordingSaverTest {

    private val context = RuntimeEnvironment.getApplication()
    private val noOpStatsSink = object : StatsSink {
        override fun record(event: StatsEvent) = Unit
        override suspend fun flushNow() = Unit
    }
    private val networkStateMonitor = mockk<NetworkStateMonitor> {
        every { canReach(any()) } returns true
    }

    // The destination folder holds nothing unless a test says otherwise.
    private val transfer = mockk<UnifiedFileOperationHandler> {
        coEvery { findFreeName(any(), any()) } coAnswers { Result.success(secondArg<String>()) }
    }
    private val saver = saverRefusing { false }
    private val nas = MediaResource(name = "NAS", path = "smb://host/share", type = ResourceType.SMB)

    @Test
    fun `upload runs under the name the destination folder has free`() = runTest {
        coEvery { transfer.findFreeName(nas.path, "clip.m4a") } returns Result.success("clip (2).m4a")
        var sentName: String? = null

        val result = saver.save(newTempFile(), "clip.m4a", nas) { _, name, _ ->
            sentName = name
            true
        }

        assertEquals("clip (2).m4a", sentName)
        assertEquals("clip (2).m4a", result.savedName)
        assertEquals("${nas.path}/clip (2).m4a", result.savedPath)
    }

    @Test
    fun `destination that cannot answer is not written to`() = runTest {
        coEvery { transfer.findFreeName(any(), any()) } returns Result.failure(IOException("offline"))
        var uploads = 0

        val result = saver.save(newTempFile(), "unasked_${System.nanoTime()}.m4a", nas) { _, _, _ ->
            uploads++
            true
        }

        assertEquals(0, uploads)
        assertEquals(SaveFallbackReason.ResourceUnavailable, result.fallbackReason)
    }

    private fun saverRefusing(
        settings: FakeSettingsRepository = FakeSettingsRepository(),
        resources: FakeResourceRepository = FakeResourceRepository(),
        refuses: (File) -> Boolean = { false },
    ) = MicRecordingSaver(
        settings,
        resources,
        LocalCaptureDestinationWriter(context, LocalDestinationClassifier(), FilesystemWriter(refuses)),
        networkStateMonitor,
        noOpStatsSink,
        transfer,
    )

    /** Writes every category straight to disk so the saved location can be asserted, unless refused. */
    private class FilesystemWriter(private val refuses: (File) -> Boolean) : LocalDestinationWriter {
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
            if (refuses(file)) return Result.failure(IOException("refused by the test writer"))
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

    private fun newTempFile(): File =
        File.createTempFile("mic_test_", ".m4a").apply { writeText("audio-bytes") }

    private fun defaultFolderFile(name: String): File =
        File(CaptureDestinationPolicy.defaultRecordingsDirectory(), name)

    @Test
    fun `refused upload falls back to the default folder`() = runTest {
        val name = "refused_${System.nanoTime()}.m4a"

        val result = saver.save(newTempFile(), name, nas) { _, _, _ -> false }

        assertTrue(result.success)
        assertEquals(SaveFallbackReason.ResourceUnavailable, result.fallbackReason)
        assertTrue("expected fallback file", defaultFolderFile(name).exists())
    }

    @Test
    fun `throwing upload falls back to the default folder`() = runTest {
        val name = "threw_${System.nanoTime()}.m4a"

        val result = saver.save(newTempFile(), name, nas) { _, _, _ -> throw IOException("transport") }

        assertEquals(SaveFallbackReason.ResourceUnavailable, result.fallbackReason)
        assertTrue("expected fallback file", defaultFolderFile(name).exists())
    }

    @Test
    fun `refused chosen folder falls back to the default folder`() = runTest {
        val dir = File(context.cacheDir, "chosen_${System.nanoTime()}").apply { mkdirs() }
        val chosen =
            MediaResource(name = "Chosen", path = dir.absolutePath, type = ResourceType.LOCAL, isWritable = true)
        val name = "local_${System.nanoTime()}.m4a"

        val result = saverRefusing { it.parentFile == dir }.save(newTempFile(), name, chosen) { _, _, _ -> false }

        assertEquals(SaveFallbackReason.ResourceWriteFailed, result.fallbackReason)
        assertEquals(chosen.name, result.resourceName)
        assertTrue("expected fallback file", defaultFolderFile(name).exists())
    }

    @Test
    fun `refused recordings folder falls back to Download`() = runTest {
        val recordings = CaptureDestinationPolicy.defaultRecordingsDirectory()
        val name = "download_${System.nanoTime()}.m4a"
        val refusingRecordings = saverRefusing { it.parentFile?.name == recordings.name }

        val result = refusingRecordings.save(newTempFile(), name, null) { _, _, _ -> false }

        assertEquals(SaveFallbackReason.ResourceWriteFailed, result.fallbackReason)
        assertEquals(CaptureDestinationPolicy.DOWNLOADS_FOLDER_LABEL, result.folderLabel)
        assertEquals(recordings.name, result.resourceName)
        assertTrue("expected Download file", File(CaptureDestinationPolicy.downloadsDirectory(), name).exists())
    }

    @Test
    fun `a recording no folder takes is reported failed and kept`() = runTest {
        val temp = newTempFile()
        val name = "lost_${System.nanoTime()}.m4a"

        val result = saverRefusing { true }.save(temp, name, null) { _, _, _ -> false }

        assertFalse(result.success)
        assertNull(result.fallbackReason)
        assertTrue("the temp file is then the only copy", temp.exists())
    }

    @Test
    fun `a configured destination that no longer exists is reported without a name`() = runTest {
        val settings = FakeSettingsRepository(AppSettings(micRecordingDestinationResourceId = "7"))
        val name = "gone_${System.nanoTime()}.m4a"

        val result = saverRefusing(settings).save(newTempFile(), name, null) { _, _, _ -> false }

        assertTrue(result.success)
        assertEquals(SaveFallbackReason.ResourceUnavailable, result.fallbackReason)
        assertNull(result.resourceName)
        assertEquals(CaptureDestinationPolicy.defaultRecordingsDirectory().name, result.folderLabel)
    }

    @Test
    fun `a read-only configured destination is reported when the browsed folder takes the clip`() = runTest {
        val dir = File(context.cacheDir, "browsed_${System.nanoTime()}").apply { mkdirs() }
        val locked = MediaResource(id = 7L, name = "Locked", path = "/locked", type = ResourceType.LOCAL)
            .copy(isWritable = false)
        val browsed =
            MediaResource(id = 8L, name = "Browsed", path = dir.absolutePath, type = ResourceType.LOCAL)
                .copy(isWritable = true)
        val settings = FakeSettingsRepository(AppSettings(micRecordingDestinationResourceId = "7"))
        val resources = FakeResourceRepository().apply { setResources(listOf(locked)) }
        val name = "standin_${System.nanoTime()}.m4a"

        val result = saverRefusing(settings, resources).save(newTempFile(), name, browsed) { _, _, _ -> false }

        assertEquals(SaveFallbackReason.ResourceUnavailable, result.fallbackReason)
        assertEquals(locked.name, result.resourceName)
        assertEquals(browsed.name, result.folderLabel)
        assertTrue("expected browsed folder file", File(dir, name).exists())
    }

    @Test
    fun `a usable configured destination is no redirect`() = runTest {
        val dir = File(context.cacheDir, "usable_${System.nanoTime()}").apply { mkdirs() }
        val configured = MediaResource(id = 7L, name = "Chosen", path = dir.absolutePath, type = ResourceType.LOCAL)
            .copy(isWritable = true)
        val settings = FakeSettingsRepository(AppSettings(micRecordingDestinationResourceId = "7"))
        val resources = FakeResourceRepository().apply { setResources(listOf(configured)) }
        val name = "usable_${System.nanoTime()}.m4a"

        val result = saverRefusing(settings, resources).save(newTempFile(), name, null) { _, _, _ -> false }

        assertNull(result.fallbackReason)
        assertTrue("expected configured folder file", File(dir, name).exists())
    }

    @Test
    fun `quick voice note never reads the configured destination`() = runTest {
        val dir = File(context.cacheDir, "configured_${System.nanoTime()}").apply { mkdirs() }
        val configured = MediaResource(
            id = 7L,
            name = "Chosen",
            path = dir.absolutePath,
            type = ResourceType.LOCAL,
            isWritable = true,
        )
        val settings = FakeSettingsRepository(AppSettings(micRecordingDestinationResourceId = "7"))
        val resources = FakeResourceRepository().apply { setResources(listOf(configured)) }
        val name = "quick_${System.nanoTime()}.m4a"

        val result = saverRefusing(settings, resources).saveToDefaultFolders(newTempFile(), name)

        assertTrue(result.success)
        assertNull(result.fallbackReason)
        assertFalse(File(dir, name).exists())
        assertTrue("expected recordings file", defaultFolderFile(name).exists())
    }

    @Test
    fun `quick voice note goes to Download when the recordings folder refuses`() = runTest {
        val recordings = CaptureDestinationPolicy.defaultRecordingsDirectory()
        val name = "quick_download_${System.nanoTime()}.m4a"
        val refusingRecordings = saverRefusing { it.parentFile?.name == recordings.name }

        val result = refusingRecordings.saveToDefaultFolders(newTempFile(), name)

        assertEquals(SaveFallbackReason.ResourceWriteFailed, result.fallbackReason)
        assertEquals(CaptureDestinationPolicy.DOWNLOADS_FOLDER_LABEL, result.folderLabel)
        assertEquals(recordings.name, result.resourceName)
        assertTrue("expected Download file", File(CaptureDestinationPolicy.downloadsDirectory(), name).exists())
    }

    @Test
    fun `quick voice note no folder takes is reported failed`() = runTest {
        val temp = newTempFile()

        val result = saverRefusing { true }.saveToDefaultFolders(temp, "quick_lost_${System.nanoTime()}.m4a")

        assertFalse(result.success)
        assertTrue("the temp file is then the only copy", temp.exists())
    }

    @Test
    fun `cancellation during upload rescues the recording locally`() = runTest {
        val temp = newTempFile()
        val name = "cancel_${System.nanoTime()}.m4a"
        lateinit var job: Job
        job = launch {
            saver.save(temp, name, nas) { _, _, _ ->
                job.cancel()
                false
            }
        }
        job.join()

        assertTrue("the save job must end cancelled", job.isCancelled)
        assertTrue("expected rescued recording", defaultFolderFile(name).exists())
        assertTrue("the caller never reaches its delete on this path", temp.exists())
    }
}
