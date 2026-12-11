package com.sza.fastmediasorter.ui.diagnostics

import androidx.lifecycle.SavedStateHandle
import com.sza.fastmediasorter.core.logging.LogArchive
import com.sza.fastmediasorter.core.logging.LogArchiveEntry
import com.sza.fastmediasorter.core.logging.LogEntryState
import com.sza.fastmediasorter.domain.model.diagnostics.LogArchiveBuildResult
import com.sza.fastmediasorter.domain.usecase.diagnostics.BuildLogArchiveUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.DiscardLogArchiveUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.ReadLogEntryPreviewUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.SaveLogArchiveToDocumentUseCase
import com.sza.fastmediasorter.domain.usecase.diagnostics.SelectLogArchiveUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** S5133: the temporary copy is discarded on cancel and kept once another app was handed it. */
@OptIn(ExperimentalCoroutinesApi::class)
class LogReviewViewModelTest {

    @get:Rule val dispatcherRule = MainDispatcherRule()

    @get:Rule val folder = TemporaryFolder()

    private val build = mockk<BuildLogArchiveUseCase>()
    private val preview = mockk<ReadLogEntryPreviewUseCase>(relaxed = true)
    private val discard = mockk<DiscardLogArchiveUseCase>(relaxed = true)
    private val save = mockk<SaveLogArchiveToDocumentUseCase>(relaxed = true)
    private val select = mockk<SelectLogArchiveUseCase>()

    private fun archive(): LogArchive = LogArchive(
        folder.newFile("FastMediaSorter-logs-1.0-20261203-120000.zip"),
        listOf(LogArchiveEntry("environment.txt", 10, LogEntryState.INCLUDED)),
    )

    private fun viewModel(
        appScope: TestScope,
        saved: SavedStateHandle = SavedStateHandle(mapOf(LogReviewActivity.EXTRA_BODY to "body")),
    ) = LogReviewViewModel(saved, build, preview, discard, save, select, appScope)

    @Test
    fun `the built archive is shown with its inventory`() = runTest(dispatcherRule.testDispatcher) {
        val built = archive()
        coEvery { build() } returns LogArchiveBuildResult.Built(built, null, archiveBytes = EXPECTED_ARCHIVE_BYTES)

        val vm = viewModel(this)
        advanceUntilIdle()

        assertFalse(vm.state.value.loading)
        assertEquals(built.file.name, vm.state.value.archiveName)
        assertEquals(EXPECTED_ARCHIVE_BYTES, vm.state.value.archiveBytes)
        assertEquals(1, vm.state.value.entries.size)
    }

    @Test
    fun `cancel before a handoff discards the copy`() = runTest(dispatcherRule.testDispatcher) {
        val built = archive()
        coEvery { build() } returns LogArchiveBuildResult.Built(built, null)
        val vm = viewModel(this)
        advanceUntilIdle()

        vm.onCancel()
        advanceUntilIdle()

        coVerify(exactly = 1) { discard(built.file) }
        assertEquals(LogReviewEvent.Finish, vm.events.first())
    }

    @Test
    fun `cancel after a handoff keeps the copy`() = runTest(dispatcherRule.testDispatcher) {
        val built = archive()
        coEvery { build() } returns LogArchiveBuildResult.Built(built, null)
        val vm = viewModel(this)
        advanceUntilIdle()

        vm.onHandedOff()
        vm.onCancel()
        advanceUntilIdle()

        coVerify(exactly = 0) { discard(any()) }
    }

    @Test
    fun `a restored handed-off review finishes without rebuilding`() = runTest(dispatcherRule.testDispatcher) {
        val saved = SavedStateHandle(mapOf(LogReviewViewModel.KEY_HANDED_OFF to true))

        val vm = viewModel(this, saved)
        advanceUntilIdle()

        coVerify(exactly = 0) { build() }
        assertEquals(LogReviewEvent.Finish, vm.events.first())
    }

    @Test
    fun `a failed build keeps the masked message with the fallback text`() = runTest(dispatcherRule.testDispatcher) {
        coEvery { build() } returns LogArchiveBuildResult.Failed
        val saved = SavedStateHandle(
            mapOf(LogReviewActivity.EXTRA_BODY to "body", LogReviewActivity.EXTRA_FALLBACK_TEXT to "crash text")
        )

        val vm = viewModel(this, saved)
        advanceUntilIdle()

        assertTrue(vm.state.value.buildFailed)
        assertTrue(vm.state.value.message.contains("crash text"))
        assertEquals(null, vm.handoffRequest()?.attachment)
    }

    @Test
    fun `the message is capped`() = runTest(dispatcherRule.testDispatcher) {
        coEvery { build() } returns LogArchiveBuildResult.Failed
        val saved = SavedStateHandle(mapOf(LogReviewActivity.EXTRA_BODY to "x".repeat(20_000)))

        val vm = viewModel(this, saved)
        advanceUntilIdle()

        assertEquals(LogReviewViewModel.MESSAGE_LIMIT_CHARS, vm.state.value.message.length)
    }

    @Test
    fun `leaving a file out sends the selected copy`() = runTest(dispatcherRule.testDispatcher) {
        val built = archive()
        val selected = LogArchiveBuildResult.Built(built, null, archiveBytes = EXPECTED_ARCHIVE_BYTES)
        coEvery { build() } returns LogArchiveBuildResult.Built(built, null)
        coEvery { select(built, setOf("app.log")) } returns selected
        val vm = viewModel(this)
        advanceUntilIdle()

        vm.onEntryIncludedChanged("app.log", included = false)
        advanceUntilIdle()

        assertEquals(setOf("app.log"), vm.state.value.leftOut)
        assertEquals(EXPECTED_ARCHIVE_BYTES, vm.state.value.archiveBytes)
        assertTrue(vm.state.value.ready)
    }

    @Test
    fun `a selection that cannot be written keeps the file ticked`() = runTest(dispatcherRule.testDispatcher) {
        val built = archive()
        coEvery { build() } returns LogArchiveBuildResult.Built(built, null)
        coEvery { select(any(), any()) } returns null
        val vm = viewModel(this)
        advanceUntilIdle()

        vm.onEntryIncludedChanged("app.log", included = false)
        advanceUntilIdle()

        assertTrue(vm.state.value.leftOut.isEmpty())
        assertEquals(LogReviewEvent.SelectionFailed, vm.events.first())
    }

    @Test
    fun `the environment summary cannot be left out`() = runTest(dispatcherRule.testDispatcher) {
        coEvery { build() } returns LogArchiveBuildResult.Built(archive(), null)
        val vm = viewModel(this)
        advanceUntilIdle()

        vm.onEntryIncludedChanged("environment.txt", included = false)
        advanceUntilIdle()

        assertTrue(vm.state.value.leftOut.isEmpty())
        coVerify(exactly = 0) { select(any(), any()) }
    }

    private companion object {
        const val EXPECTED_ARCHIVE_BYTES = 4096L
    }
}
