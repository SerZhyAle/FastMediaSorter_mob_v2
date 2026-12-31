package com.sza.fastmediasorter.ui.browse.managers

import com.sza.fastmediasorter.domain.model.FolderUnavailableException
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.MediaScanner
import com.sza.fastmediasorter.domain.usecase.MediaScannerFactory
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.testing.withPinnedPoolDispatchers
import com.sza.fastmediasorter.ui.browse.BrowseState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** A subfolder deleted while it is open reports to the same owner as a lost resource root. */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowseNavigationLostFolderTest {

    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    @Test
    fun `deleted subfolder goes to the lost folder owner without an error event`() =
        runTest(dispatcherRule.testDispatcher) {
            val rootPath = "/storage/emulated/0/Download"
            val lostPath = "$rootPath/WalkGone"
            val resource = createMediaResource(
                name = "Downloads",
                path = rootPath,
                type = ResourceType.LOCAL,
                scanSubdirectories = true,
                showSubfoldersAsItems = true,
            )
            val scanner = mockk<MediaScanner>(relaxed = true)
            coEvery {
                scanner.listDirectoryContents(lostPath, any(), any(), any(), any())
            } throws FolderUnavailableException(lostPath)
            val scannerFactory = mockk<MediaScannerFactory>()
            every { scannerFactory.getScanner(ResourceType.LOCAL) } returns scanner
            val state = MutableStateFlow(
                BrowseState(resource = resource, isSubfolderMode = true, currentPath = lostPath)
            )
            var events = 0
            var lostFolder: String? = null
            val manager = BrowseNavigationManager(
                context = mockk(relaxed = true),
                scope = TestScope(dispatcherRule.testDispatcher),
                ioDispatcher = dispatcherRule.testDispatcher,
                stateFlow = state,
                updateState = { transform -> state.value = transform(state.value) },
                sendEvent = { events++ },
                setLoading = {},
                mediaScannerFactory = scannerFactory,
                cancelLoad = {},
                onLoadMediaFiles = {},
                onLoadResource = {},
            )
            manager.onFolderUnavailable = { _, error -> lostFolder = error.path }

            withPinnedPoolDispatchers(dispatcherRule.testDispatcher) {
                manager.reloadCurrentSubfolder(lostPath)
                advanceUntilIdle()
            }

            assertEquals(lostPath, lostFolder)
            assertEquals(0, events)
        }
}
