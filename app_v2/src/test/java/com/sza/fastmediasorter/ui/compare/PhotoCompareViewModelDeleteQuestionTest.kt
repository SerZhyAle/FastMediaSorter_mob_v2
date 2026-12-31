package com.sza.fastmediasorter.ui.compare

import com.sza.fastmediasorter.domain.compare.ComparePaneSlot
import com.sza.fastmediasorter.domain.compare.ComparePhotoItem
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.usecase.DeleteWithConsentUseCase
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.GetSettingsSnapshotUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** A photo of another app is asked about by Android; the compare screen must not ask the same thing first. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhotoCompareViewModelDeleteQuestionTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher())

    private val deleteWithConsent = mockk<DeleteWithConsentUseCase>()
    private val getSettings = mockk<GetSettingsSnapshotUseCase> {
        coEvery { this@mockk.invoke() } returns AppSettings(allowDelete = true)
    }
    private val favorites = mockk<FavoritesUseCase> {
        coEvery { getFavoritesForPaths(any()) } returns emptyMap()
    }

    @Test
    fun `a photo Android asks about is deleted without the app's own question`() = runTest {
        coEvery { deleteWithConsent.isAskedBySystem(any()) } returns true
        coEvery { deleteWithConsent.invoke(any(), any(), any(), any()) } returns setOf(FIRST)
        val viewModel = createViewModel()

        viewModel.requestDelete(ComparePaneSlot.FIRST)

        val event = viewModel.events.first() as PhotoCompareEvent.FinishWithResult
        assertEquals(listOf(FIRST), event.removedPaths)
        assertEquals(SECOND, event.winnerPath)
    }

    @Test
    fun `a photo the app may delete by itself is asked about by the app`() = runTest {
        coEvery { deleteWithConsent.isAskedBySystem(any()) } returns false
        val viewModel = createViewModel()

        viewModel.requestDelete(ComparePaneSlot.FIRST)

        val event = viewModel.events.first() as PhotoCompareEvent.RequestDeleteConfirm
        assertEquals(FIRST, event.item.path)
        coVerify(exactly = 0) { deleteWithConsent.invoke(any(), any(), any(), any()) }
    }

    private fun createViewModel() = PhotoCompareViewModel(
        getResourcesUseCase = mockk(relaxed = true),
        getSettingsSnapshotUseCase = getSettings,
        favoritesUseCase = favorites,
        deleteWithConsent = deleteWithConsent,
        fileOperationUseCase = mockk(relaxed = true),
        getDestinationsUseCase = mockk(relaxed = true),
        resolveCompareImageRequestUseCase = mockk(relaxed = true),
        mutationRecorder = mockk(relaxed = true),
        ioDispatcher = mainDispatcherRule.testDispatcher,
    ).apply { initialize(photo(FIRST), photo(SECOND)) }

    private fun photo(path: String) = ComparePhotoItem(
        path = path,
        name = path.substringAfterLast('/'),
        type = MediaType.IMAGE,
        size = 1L,
        createdDate = 1L,
    )

    private companion object {
        const val FIRST = "/storage/emulated/0/DCIM/a.jpg"
        const val SECOND = "/storage/emulated/0/DCIM/b.jpg"
    }
}
