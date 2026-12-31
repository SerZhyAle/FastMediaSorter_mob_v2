package com.sza.fastmediasorter.ui.duplicates

import android.content.Context
import com.sza.fastmediasorter.core.security.SourcePinProofs
import com.sza.fastmediasorter.domain.model.DuplicateDetectionResult
import com.sza.fastmediasorter.domain.model.DuplicateGroup
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.mutation.MutationRecorder
import com.sza.fastmediasorter.domain.repository.DuplicateHashRepository
import com.sza.fastmediasorter.domain.usecase.DeleteFilesUseCase
import com.sza.fastmediasorter.domain.usecase.DeleteWithConsentUseCase
import com.sza.fastmediasorter.domain.usecase.DetectDuplicatesUseCase
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.RefreshResourceFileCountsUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.testing.createMediaFile
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.testing.fakes.FakeResourceRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DuplicatesViewModelPinGateTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher())

    private val context = mockk<Context>(relaxed = true)
    private val resourceRepository = FakeResourceRepository()
    private val detectDuplicatesUseCase = mockk<DetectDuplicatesUseCase>()
    private val deleteFilesUseCase = mockk<DeleteFilesUseCase>(relaxed = true)
    private val hashRepository = mockk<DuplicateHashRepository>(relaxed = true)
    private val mutationRecorder = mockk<MutationRecorder>(relaxed = true)
    private val refreshResourceFileCounts = mockk<RefreshResourceFileCountsUseCase>(relaxed = true)

    @Before
    fun setup() {
        every { detectDuplicatesUseCase.detect(any()) } returns flowOf(
            DuplicateDetectionResult(
                groups = emptyList(),
                totalFilesScanned = 0,
                totalWastedBytes = 0L,
                durationMs = 0L,
            )
        )
    }

    private fun createViewModel(): DuplicatesViewModel = DuplicatesViewModel(
        context = context,
        resourceRepository = resourceRepository,
        detectDuplicatesUseCase = detectDuplicatesUseCase,
        deleteFilesUseCase = deleteFilesUseCase,
        deleteWithConsent = DeleteWithConsentUseCase(context, deleteFilesUseCase, mainDispatcherRule.testDispatcher),
        hashRepository = hashRepository,
        mutationRecorder = mutationRecorder,
        refreshResourceFileCounts = refreshResourceFileCounts,
        applicationScope = CoroutineScope(mainDispatcherRule.testDispatcher),
        ioDispatcher = mainDispatcherRule.testDispatcher,
    )

    @Test
    fun `startScan requests PIN before scanning a protected source and cancel reads nothing`() = runTest {
        val locked = createMediaResource(id = 1L, name = "Vault", accessPin = "0421")
        resourceRepository.setResources(listOf(locked))
        val vm = createViewModel()
        vm.toggleResourceSelection(locked.id)

        vm.startScan()

        val event = vm.events.first()
        assertTrue(event is DuplicatesEvent.RequestResourcePin)
        assertEquals(locked.id, (event as DuplicatesEvent.RequestResourcePin).resource.id)
        vm.onResourcePinCancelled()
        verify(exactly = 0) { detectDuplicatesUseCase.detect(any()) }
    }

    @Test
    fun `unlocking one protected source never unlocks a second protected source`() = runTest {
        val first = createMediaResource(id = 1L, name = "Vault A", accessPin = "1111")
        val second = createMediaResource(id = 2L, name = "Vault B", accessPin = "2222")
        resourceRepository.setResources(listOf(first, second))
        val vm = createViewModel()
        vm.toggleResourceSelection(first.id)
        vm.toggleResourceSelection(second.id)

        vm.startScan()
        val firstPrompt = vm.events.first() as DuplicatesEvent.RequestResourcePin
        assertEquals(first.id, firstPrompt.resource.id)
        verify(exactly = 0) { detectDuplicatesUseCase.detect(any()) }

        vm.onResourcePinValidated(first.id)
        val secondPrompt = vm.events.first() as DuplicatesEvent.RequestResourcePin
        assertEquals(second.id, secondPrompt.resource.id)
        verify(exactly = 0) { detectDuplicatesUseCase.detect(any()) }

        vm.onResourcePinValidated(second.id)
        verify(timeout = VERIFY_TIMEOUT_MS, exactly = 1) { detectDuplicatesUseCase.detect(any()) }
    }

    @Test
    fun `valid Browse single-use proof unlocks only the pinned source`() = runTest {
        val pinned = createMediaResource(id = 10L, name = "Pinned Vault", accessPin = "1234")
        val other = createMediaResource(id = 20L, name = "Other Vault", accessPin = "5678")
        resourceRepository.setResources(listOf(pinned, other))
        val proof = SourcePinProofs.issue(pinned.id)

        val vm = createViewModel()
        vm.initWithResource(pinned.id, autoDelete = false, launchProof = proof)
        vm.toggleResourceSelection(other.id)

        vm.startScan()
        val prompt = vm.events.first() as DuplicatesEvent.RequestResourcePin
        assertEquals(other.id, prompt.resource.id)
        verify(exactly = 0) { detectDuplicatesUseCase.detect(any()) }
    }

    @Test
    fun `deleteSelectedFiles records Mutation Delete for confirmed deletions`() = runTest {
        val resource = createMediaResource(id = 7L, name = "Downloads", path = "/sdcard/Download/src")
        val keep = createMediaFile(
            name = "dup_a.png",
            path = "/sdcard/Download/src/dup_a.png",
            size = 530L,
            resourceId = resource.id,
            lastModified = 100L,
        )
        val extra = createMediaFile(
            name = "dup_b.png",
            path = "/sdcard/Download/src/dup_b.png",
            size = 530L,
            resourceId = resource.id,
            lastModified = 200L,
        )
        every { detectDuplicatesUseCase.detect(any()) } returns flowOf(
            DuplicateDetectionResult(
                groups = listOf(DuplicateGroup(fullHash = "hash1", fileSize = 530L, files = listOf(keep, extra))),
                totalFilesScanned = 2,
                totalWastedBytes = 530L,
                durationMs = 10L,
            )
        )
        coEvery { deleteFilesUseCase(any()) } returns FileOperationResult.Success(
            processedCount = 1,
            operation = FileOperation.Delete(emptyList()),
        )
        resourceRepository.setResources(listOf(resource))

        val vm = createViewModel()
        vm.initWithResource(resource.id, autoDelete = false)
        vm.startScan()
        vm.toggleExtraCopiesSelection()
        vm.deleteSelectedFiles()

        verify(timeout = VERIFY_TIMEOUT_MS, exactly = 1) {
            mutationRecorder.recordDelete(resource.id, extra.path, ResourceType.LOCAL)
        }
    }

    @Test
    fun `deleteSelectedFiles skips Mutation Delete when deletion fails`() = runTest {
        val resource = createMediaResource(id = 8L, name = "Downloads", path = "/sdcard/Download/src")
        val keep = createMediaFile(
            name = "dup_a.png",
            path = "/sdcard/Download/src/dup_a.png",
            size = 530L,
            resourceId = resource.id,
            lastModified = 100L,
        )
        val extra = createMediaFile(
            name = "dup_b.png",
            path = "/sdcard/Download/src/dup_b.png",
            size = 530L,
            resourceId = resource.id,
            lastModified = 200L,
        )
        every { detectDuplicatesUseCase.detect(any()) } returns flowOf(
            DuplicateDetectionResult(
                groups = listOf(DuplicateGroup(fullHash = "hash2", fileSize = 530L, files = listOf(keep, extra))),
                totalFilesScanned = 2,
                totalWastedBytes = 530L,
                durationMs = 10L,
            )
        )
        coEvery { deleteFilesUseCase(any()) } returns FileOperationResult.Failure(error = "denied")
        resourceRepository.setResources(listOf(resource))

        val vm = createViewModel()
        vm.initWithResource(resource.id, autoDelete = false)
        vm.startScan()
        vm.toggleExtraCopiesSelection()
        vm.deleteSelectedFiles()

        verify(exactly = 0) { mutationRecorder.recordDelete(any(), any(), any()) }
    }

    private companion object {
        const val VERIFY_TIMEOUT_MS = 1000L
    }
}
