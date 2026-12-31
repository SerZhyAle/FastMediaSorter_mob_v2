package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortExecutionResult
import com.sza.fastmediasorter.domain.model.autosort.AutoSortIssueCode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortMediaFlags
import com.sza.fastmediasorter.domain.model.autosort.AutoSortPreviewItem
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.mutation.MutationRecorder
import com.sza.fastmediasorter.domain.repository.AutoSortRuleRepository
import com.sza.fastmediasorter.domain.repository.AutoSortTransferGateway
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SourceDeleteNeedsConsent
import com.sza.fastmediasorter.domain.usecase.GetMediaFilesUseCase
import com.sza.fastmediasorter.domain.usecase.RefreshResourceFileCountsUseCase
import com.sza.fastmediasorter.testing.createMediaFile
import com.sza.fastmediasorter.testing.createMediaResource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AutoSortEngineUseCaseTest {

    private val ruleRepo = mockk<AutoSortRuleRepository>()
    private val resourceRepo = mockk<ResourceRepository>()
    private val getMediaFiles = mockk<GetMediaFilesUseCase>()
    private val gateway = mockk<AutoSortTransferGateway>(relaxed = true)
    private val mutationRecorder = mockk<MutationRecorder>(relaxed = true)
    private val refreshCounts = mockk<RefreshResourceFileCountsUseCase>(relaxed = true)

    private val source = createMediaResource(
        id = 1L,
        name = "Downloads",
        path = "/storage/emulated/0/Download",
        type = ResourceType.LOCAL,
        isWritable = true,
    )
    private val target = createMediaResource(
        id = 2L,
        name = "Pictures",
        path = "/storage/emulated/0/Pictures",
        type = ResourceType.LOCAL,
        isWritable = true,
    )

    @Test
    fun `preview uses first matching rule and flags counter-suffix conflict rename`() = runTest {
        val screenshotRule = AutoSortRule(
            id = 11L,
            name = "Screenshots",
            sourceResourceId = 1L,
            priorityOrder = 0,
            mediaTypesMask = AutoSortMediaFlags.PHOTOS,
            namePattern = "Screenshot",
            action = AutoSortAction.MOVE,
            targetResourceId = 2L,
            targetSubfolder = "Screenshots",
        )
        val fallbackPhotoRule = AutoSortRule(
            id = 12L,
            name = "All photos",
            sourceResourceId = 1L,
            priorityOrder = 1,
            mediaTypesMask = AutoSortMediaFlags.PHOTOS,
            action = AutoSortAction.COPY,
            targetResourceId = 2L,
        )
        val files = listOf(
            createMediaFile(
                name = "Screenshot_1.png",
                path = "${source.path}/Screenshot_1.png",
                type = MediaType.IMAGE,
            ),
            createMediaFile(name = "photo.jpg", path = "${source.path}/photo.jpg", type = MediaType.IMAGE),
        )
        coEvery { resourceRepo.getResourceById(1L) } returns source
        coEvery { resourceRepo.getResourceById(2L) } returns target
        coEvery { ruleRepo.getEnabledBySourceResourceSync(1L) } returns listOf(screenshotRule, fallbackPhotoRule)
        coEvery { gateway.isResourceReachable(any()) } returns true
        coEvery { gateway.isResourceWritable(any()) } returns true
        coEvery { getMediaFiles.invoke(any(), any(), any(), any(), forceFullScan = true) } returns flowOf(files)
        coEvery { gateway.listExistingNames("${target.path}/Screenshots") } returns Result.success(
            setOf("Screenshot_1.png"),
        )
        coEvery { gateway.listExistingNames(target.path) } returns Result.success(emptySet())

        val previewUseCase = PreviewAutoSortRulesUseCase(ruleRepo, resourceRepo, getMediaFiles, gateway)
        val preview = previewUseCase(sourceResourceId = 1L)

        assertNull(preview.blockingIssue)
        assertEquals(2, preview.items.size)
        assertEquals(11L, preview.items[0].ruleId)
        assertEquals("Screenshot_1 (2).png", preview.items[0].plannedFileName)
        assertTrue(preview.items[0].isRenamedOnConflict)
        assertEquals(12L, preview.items[1].ruleId)
        assertEquals("photo.jpg", preview.items[1].plannedFileName)
    }

    @Test
    fun `preview blocks read-only source folder for move rule without transfers`() = runTest {
        val readOnlySource = source.copy(isReadOnly = true, isWritable = false)
        val moveRule = AutoSortRule(
            id = 1L,
            name = "Move",
            sourceResourceId = 1L,
            action = AutoSortAction.MOVE,
            targetResourceId = 2L,
        )
        coEvery { resourceRepo.getResourceById(1L) } returns readOnlySource
        coEvery { ruleRepo.getEnabledBySourceResourceSync(1L) } returns listOf(moveRule)

        val previewUseCase = PreviewAutoSortRulesUseCase(ruleRepo, resourceRepo, getMediaFiles, gateway)
        val preview = previewUseCase(sourceResourceId = 1L)

        assertEquals(AutoSortIssueCode.SOURCE_READ_ONLY, preview.blockingIssue?.code)
        assertTrue(preview.items.isEmpty())
    }

    @Test
    fun `preview reports the source as offline when it cannot be listed`() = runTest {
        val moveRule = AutoSortRule(
            id = 1L,
            name = "Move",
            sourceResourceId = 1L,
            action = AutoSortAction.MOVE,
            targetResourceId = 2L,
        )
        coEvery { resourceRepo.getResourceById(1L) } returns source
        coEvery { resourceRepo.getResourceById(2L) } returns target
        coEvery { ruleRepo.getEnabledBySourceResourceSync(1L) } returns listOf(moveRule)
        coEvery { gateway.isResourceReachable(any()) } returns true
        coEvery { gateway.isResourceWritable(any()) } returns true
        coEvery { getMediaFiles.invoke(any(), any(), any(), any(), forceFullScan = true) } returns
            flow { throw IOException("Cloud listing failed") }

        val previewUseCase = PreviewAutoSortRulesUseCase(ruleRepo, resourceRepo, getMediaFiles, gateway)
        val preview = previewUseCase(sourceResourceId = 1L)

        assertEquals(AutoSortIssueCode.SOURCE_OFFLINE, preview.blockingIssue?.code)
        assertTrue(preview.items.isEmpty())
    }

    @Test
    fun `execute honors item selection and undo reverses moved and copied files`() = runTest {
        val previewUseCase = PreviewAutoSortRulesUseCase(ruleRepo, resourceRepo, getMediaFiles, gateway)
        val executeUseCase = ExecuteAutoSortRulesUseCase(
            previewUseCase,
            resourceRepo,
            gateway,
            mutationRecorder,
            refreshCounts,
            mockk(),
        )
        val undoUseCase = UndoAutoSortBatchUseCase(gateway, resourceRepo, mutationRecorder, refreshCounts)

        coEvery { resourceRepo.getResourceById(1L) } returns source
        coEvery { resourceRepo.getResourceById(2L) } returns target
        coEvery { gateway.ensureDirectoryChain(target.path, listOf("Screenshots")) } returns Result.success(
            "${target.path}/Screenshots",
        )
        // The write-time re-resolve finds a.png taken; a Result-returning answers{} lambda is not unboxed by mockk.
        coEvery { gateway.findFreeName("${target.path}/Screenshots", "a.png") } returns Result.success("a (2).png")
        coEvery { gateway.moveFileToPath(any(), any()) } returns Result.success("${target.path}/Screenshots/a (2).png")
        // Undo asks for a free name in the source folder so a newer same-named file is never overwritten.
        coEvery { gateway.findFreeName(source.path, "a.png") } returns Result.success("a.png")
        coEvery { gateway.deleteFile(any()) } returns Result.success(Unit)

        val items = listOf(
            com.sza.fastmediasorter.domain.model.autosort.AutoSortPreviewItem(
                file = createMediaFile(name = "a.png", path = "${source.path}/a.png"),
                ruleId = 1L,
                ruleName = "Screenshots",
                action = AutoSortAction.MOVE,
                targetResourceId = 2L,
                targetResourceName = target.name,
                targetDirectoryPath = "${target.path}/Screenshots",
                displayDestinationFolder = "Pictures/Screenshots",
                plannedFileName = "a (2).png",
                isRenamedOnConflict = true,
                selected = true,
            ),
            com.sza.fastmediasorter.domain.model.autosort.AutoSortPreviewItem(
                file = createMediaFile(name = "b.png", path = "${source.path}/b.png"),
                ruleId = 2L,
                ruleName = "Skipped",
                action = AutoSortAction.COPY,
                targetResourceId = 2L,
                targetResourceName = target.name,
                targetDirectoryPath = target.path,
                displayDestinationFolder = "Pictures",
                plannedFileName = "b.png",
                isRenamedOnConflict = false,
                selected = false,
            ),
        )

        val result = executeUseCase(sourceResourceId = 1L, items = items)
        assertEquals(1, result.movedCount)
        assertEquals(0, result.copiedCount)
        assertEquals(1, result.renamedItems.size)
        assertEquals("a (2).png", result.renamedItems.first().finalName)
        coVerify(exactly = 1) { gateway.moveFileToPath("${source.path}/a.png", "${target.path}/Screenshots/a (2).png") }
        coVerify(exactly = 0) { gateway.copyFileToPath(any(), any()) }

        val undoResult = undoUseCase(result.undoRecords)
        assertEquals(emptyList<String>(), undoResult.errors)
        assertEquals(1, undoResult.restoredCount)
        coVerify(exactly = 1) { gateway.moveFileToPath("${target.path}/Screenshots/a (2).png", "${source.path}/a.png") }
    }

    @Test
    fun `preview leaves out a file that already lies in its target folder`() = runTest {
        val sortedInside = createMediaResource(
            id = 2L,
            name = "Sorted",
            path = "${source.path}/Sorted/",
            type = ResourceType.LOCAL,
            isWritable = true,
        )
        val rule = AutoSortRule(
            id = 1L,
            name = "All photos",
            sourceResourceId = 1L,
            action = AutoSortAction.MOVE,
            targetResourceId = 2L,
        )
        val files = listOf("${source.path}/new.jpg", "${source.path}/Sorted/old.jpg").map { path ->
            createMediaFile(name = path.substringAfterLast('/'), path = path, type = MediaType.IMAGE)
        }
        coEvery { resourceRepo.getResourceById(1L) } returns source
        coEvery { resourceRepo.getResourceById(2L) } returns sortedInside
        coEvery { ruleRepo.getEnabledBySourceResourceSync(1L) } returns listOf(rule)
        coEvery { gateway.isResourceReachable(any()) } returns true
        coEvery { gateway.isResourceWritable(any()) } returns true
        coEvery { gateway.listExistingNames(any()) } returns Result.success(setOf("old.jpg"))
        coEvery { getMediaFiles.invoke(any(), any(), any(), any(), forceFullScan = true) } returns flowOf(files)

        val preview = PreviewAutoSortRulesUseCase(ruleRepo, resourceRepo, getMediaFiles, gateway)(1L)

        assertEquals(listOf("new.jpg"), preview.items.map { it.file.name })
    }

    @Test
    fun `run without a screen removes a copy when Android guards the original and goes on`() = runTest {
        stubFlatMove("a.png", "b.png")
        coEvery { gateway.moveFileToPath(any(), "${target.path}/a.png") } returns
            Result.failure(SourceDeleteNeedsConsent("${target.path}/a.png"))
        coEvery { gateway.moveFileToPath(any(), "${target.path}/b.png") } returns
            Result.failure(SourceDeleteNeedsConsent("${target.path}/b.png"))

        val result = headlessRun("a.png", "b.png")

        assertTrue(result.permissionRequired)
        assertEquals(0, result.movedCount)
        assertEquals(1, result.errors.size)
        coVerify(exactly = 1) { gateway.deleteFile("${target.path}/a.png") }
        coVerify(exactly = 1) { gateway.deleteFile("${target.path}/b.png") }
    }

    @Test
    fun `run without a screen leaves a guarded file alone and moves the next one`() = runTest {
        stubFlatMove("a.png", "b.png")
        coEvery { gateway.moveNeedsConsent("${source.path}/a.png") } returns true
        coEvery { gateway.moveFileToPath(any(), any()) } returns Result.success("${target.path}/b.png")

        val result = headlessRun("a.png", "b.png")

        assertTrue(result.permissionRequired)
        assertEquals(1, result.movedCount)
        assertEquals(1, result.errors.size)
        coVerify(exactly = 0) { gateway.moveFileToPath("${source.path}/a.png", any()) }
    }

    private fun stubFlatMove(vararg names: String) {
        coEvery { resourceRepo.getResourceById(1L) } returns source
        coEvery { resourceRepo.getResourceById(2L) } returns target
        coEvery { gateway.ensureDirectoryChain(target.path, emptyList()) } returns Result.success(target.path)
        names.forEach { name ->
            coEvery { gateway.findFreeName(target.path, name) } returns Result.success(name)
        }
        coEvery { gateway.deleteFile(any()) } returns Result.success(Unit)
    }

    private suspend fun headlessRun(vararg names: String): AutoSortExecutionResult {
        val executeUseCase = ExecuteAutoSortRulesUseCase(
            PreviewAutoSortRulesUseCase(ruleRepo, resourceRepo, getMediaFiles, gateway),
            resourceRepo,
            gateway,
            mutationRecorder,
            refreshCounts,
            mockk(),
        )
        val items = names.map { name ->
            AutoSortPreviewItem(
                file = createMediaFile(name = name, path = "${source.path}/$name"),
                ruleId = 1L,
                ruleName = "All photos",
                action = AutoSortAction.MOVE,
                targetResourceId = 2L,
                targetResourceName = target.name,
                targetDirectoryPath = target.path,
                displayDestinationFolder = "Pictures",
                plannedFileName = name,
                isRenamedOnConflict = false,
                selected = true,
            )
        }

        return executeUseCase(sourceResourceId = 1L, items = items)
    }
}
