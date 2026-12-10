package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.capture.CameraCaptureSaver
import com.sza.fastmediasorter.data.capture.CameraCaptureTarget
import com.sza.fastmediasorter.data.capture.SaveResult
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.CaptureSaveFallback
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.testing.fakes.FakeResourceRepository
import com.sza.fastmediasorter.testing.fakes.FakeSettingsRepository
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Destination chain of [SaveCapturedMediaUseCase]: the chosen destination, then the camera folder,
 * with every miss reported. The saver is stubbed to answer per target, so only the walk is judged;
 * its own routing is covered by `CameraCaptureSaverTest`.
 */
class SaveCapturedMediaUseCaseTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val saver = mockk<CameraCaptureSaver>()
    private val settings = FakeSettingsRepository()
    private val resources = FakeResourceRepository()
    private val network = mockk<NetworkStateMonitor> { every { canReach(any()) } returns true }
    private val transfer = mockk<UnifiedFileOperationHandler>()
    private val refreshCounts = mockk<RefreshResourceFileCountsUseCase>(relaxed = true)
    private val useCase = SaveCapturedMediaUseCase(
        saver,
        settings,
        resources,
        network,
        transfer,
        dagger.Lazy { refreshCounts },
    )

    private val triedTargets = mutableListOf<CameraCaptureTarget>()
    private var chosenFolderRefuses = false

    @Before
    fun stubSaver() {
        coEvery { saver.save(any(), any(), any(), any(), any()) } coAnswers {
            val temp = firstArg<File>()
            val name = secondArg<String>()
            val target = thirdArg<CameraCaptureTarget>()
            triedTargets += target
            if (target is CameraCaptureTarget.Resource && target.type.isNetworkResource) {
                val upload = arg<suspend (File, String, CameraCaptureTarget.Resource) -> Boolean>(UPLOAD_ARG)
                upload(temp, name, target)
            }
            if (target is CameraCaptureTarget.Resource && chosenFolderRefuses) {
                SaveResult.Failure.Generic
            } else {
                SaveResult.Success(pathIn(target, name))
            }
        }
    }

    @Test
    fun `chosen local folder takes the capture with nothing to report`() = runTest {
        val chosen = resource(ResourceType.LOCAL, LOCAL_PATH)
        choosePhotoDestination(chosen)
        val temp = capture()

        val saved = useCase(temp, isVideo = false)

        assertEquals(listOf(targetOf(chosen)), triedTargets)
        assertNull(saved.fallback)
        assertEquals("$LOCAL_PATH/${temp.name}", saved.openableLocation)
        assertEquals(chosen.name, useCase.firstTargetName(isVideo = false))
        coVerify(exactly = 1) { refreshCounts.refreshLocalAndVirtualCounts(listOf("$LOCAL_PATH/${temp.name}")) }
    }

    @Test
    fun `refusing chosen folder hands over to the camera folder and is named`() = runTest {
        val chosen = resource(ResourceType.LOCAL, LOCAL_PATH)
        choosePhotoDestination(chosen)
        chosenFolderRefuses = true

        val saved = useCase(capture(), isVideo = false)

        assertEquals(listOf(targetOf(chosen), CameraCaptureTarget.CameraFolder), triedTargets)
        assertEquals(cameraFallback(chosen.name), saved.fallback)
    }

    @Test
    fun `deleted resource falls back to the camera folder and names no resource`() = runTest {
        settings.setSettings(AppSettings(cameraPhotosDestinationResourceId = "99"))

        val saved = useCase(capture(), isVideo = false)

        assertEquals(listOf<CameraCaptureTarget>(CameraCaptureTarget.CameraFolder), triedTargets)
        assertEquals(cameraFallback(null), saved.fallback)
        assertEquals(CaptureDestinationPolicy.CAMERA_FOLDER_LABEL, useCase.firstTargetName(isVideo = false))
    }

    @Test
    fun `network destination keeps a view copy for the screen`() = runTest {
        val chosen = resource(ResourceType.SMB, NETWORK_PATH)
        choosePhotoDestination(chosen)
        coEvery { transfer.executeCopy(any(), any(), any(), any()) } returns Result.success(NETWORK_PATH)
        val temp = capture()
        val viewDir = folder.newFolder("view")

        val saved = useCase(temp, isVideo = false, viewCopyDir = viewDir)

        assertNull(saved.fallback)
        assertEquals(File(viewDir, temp.name).absolutePath, saved.openableLocation)
        assertEquals(CONTENT, File(viewDir, temp.name).readText())
    }

    @Test
    fun `unreachable network destination is not tried and the redirect names it`() = runTest {
        val chosen = resource(ResourceType.SMB, NETWORK_PATH)
        choosePhotoDestination(chosen)
        every { network.canReach(ResourceType.SMB) } returns false

        val saved = useCase(capture(), isVideo = false)

        assertEquals(listOf<CameraCaptureTarget>(CameraCaptureTarget.CameraFolder), triedTargets)
        assertEquals(cameraFallback(chosen.name), saved.fallback)
        coVerify(exactly = 0) { transfer.executeCopy(any(), any(), any(), any()) }
    }

    private fun choosePhotoDestination(chosen: MediaResource) {
        resources.setResources(listOf(chosen))
        settings.setSettings(AppSettings(cameraPhotosDestinationResourceId = chosen.id.toString()))
    }

    private fun resource(type: ResourceType, path: String) =
        MediaResource(id = 1L, name = "Shots", path = path, type = type, isWritable = true)

    private fun targetOf(resource: MediaResource): CameraCaptureTarget =
        CameraCaptureTarget.Resource(resource.id, resource.name, resource.path, resource.type)

    private fun cameraFallback(unavailableName: String?) =
        CaptureSaveFallback(CaptureDestinationPolicy.CAMERA_FOLDER_LABEL, unavailableName)

    private fun pathIn(target: CameraCaptureTarget, name: String): String = when (target) {
        is CameraCaptureTarget.Resource -> "${target.path}/$name"
        CameraCaptureTarget.CameraFolder -> "/camera/$name"
    }

    private fun capture(): File = folder.newFile("photo_261203_060000.jpg").apply { writeText(CONTENT) }

    private companion object {
        const val LOCAL_PATH = "/storage/shots"
        const val NETWORK_PATH = "smb://host/share"
        const val CONTENT = "jpeg-bytes"
        const val UPLOAD_ARG = 4
    }
}
