package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import android.view.View
import androidx.lifecycle.SavedStateHandle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.MediaScannerFactory
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.FolderScrollPosition
import com.sza.fastmediasorter.ui.browse.MediaFileAdapter
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Verifies per-folder scroll persistence, returned-folder tracking, SavedStateHandle survival,
 * target resolution fallback order, and viewport capture for FMSAND-6116.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowseFolderScrollPositionTest {

    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    private fun createManager(
        state: MutableStateFlow<BrowseState>,
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
    ): BrowseNavigationManager = BrowseNavigationManager(
        context = mockk<Context>(relaxed = true),
        scope = TestScope(dispatcherRule.testDispatcher),
        ioDispatcher = dispatcherRule.testDispatcher,
        stateFlow = state,
        updateState = { transform -> state.value = transform(state.value) },
        sendEvent = {},
        setLoading = {},
        mediaScannerFactory = mockk<MediaScannerFactory>(relaxed = true),
        cancelLoad = {},
        onLoadMediaFiles = {},
        onLoadResource = {},
    ).also { it.attachSavedStateHandle(savedStateHandle) }

    private fun folder(name: String, path: String): MediaFile = MediaFile(
        name = name,
        path = path,
        type = MediaType.IMAGE,
        size = 0L,
        createdDate = 0L,
        isDirectory = true,
    )

    private fun rootState(): MutableStateFlow<BrowseState> = MutableStateFlow(
        BrowseState(
            resource = createMediaResource(
                name = "SZAMEDIA D",
                path = ROOT_PATH,
                type = ResourceType.SMB,
                scanSubdirectories = true,
                showSubfoldersAsItems = true,
            ),
            isSubfolderMode = true,
            currentPath = ROOT_PATH,
        )
    )

    @Test
    fun multiLevelNavigation_backRestoresEachParentScrollAndReturnedFolder() {
        val state = rootState()
        val manager = createManager(state)
        val rootScroll = FolderScrollPosition(
            firstVisiblePosition = ROOT_SCROLL_POS,
            topOffsetPx = ROOT_SCROLL_OFFSET_PX,
            anchorPath = "$ROOT_PATH/folder_055",
        )
        val midScroll = FolderScrollPosition(
            firstVisiblePosition = MID_SCROLL_POS,
            topOffsetPx = MID_SCROLL_OFFSET_PX,
            anchorPath = "$MID_PATH/sub_012",
        )

        manager.navigateToFolder(folder("folder_055", MID_PATH), rootScroll)
        assertNull(state.value.returnedFolderPath)
        assertEquals(0, state.value.pendingFolderScrollRestore?.position?.firstVisiblePosition)

        manager.navigateToFolder(folder("sub_012", LEAF_PATH), midScroll)
        assertNull(state.value.returnedFolderPath)

        assertTrue(manager.navigateBack())
        assertEquals(LEAF_PATH, state.value.returnedFolderPath)
        val midRestore = state.value.pendingFolderScrollRestore
        assertNotNull(midRestore)
        assertEquals(MID_PATH, midRestore?.folderKey)
        assertEquals(MID_SCROLL_POS, midRestore?.position?.firstVisiblePosition)
        assertEquals(MID_SCROLL_OFFSET_PX, midRestore?.position?.topOffsetPx)
        assertEquals(LEAF_PATH, midRestore?.position?.returnedFolderPath)

        assertTrue(manager.navigateBack())
        assertEquals(MID_PATH, state.value.returnedFolderPath)
        val rootRestore = state.value.pendingFolderScrollRestore
        assertNotNull(rootRestore)
        assertEquals(ROOT_PATH, rootRestore?.folderKey)
        assertEquals(ROOT_SCROLL_POS, rootRestore?.position?.firstVisiblePosition)
        assertEquals(ROOT_SCROLL_OFFSET_PX, rootRestore?.position?.topOffsetPx)
        assertEquals(MID_PATH, rootRestore?.position?.returnedFolderPath)
    }

    @Test
    fun navigateToDepth_restoresRootScrollAndMarksDirectChildFolder() {
        val state = rootState()
        val manager = createManager(state)
        val rootScroll = FolderScrollPosition(
            firstVisiblePosition = ROOT_SCROLL_POS,
            topOffsetPx = ROOT_SCROLL_OFFSET_PX,
            anchorPath = MID_PATH,
        )

        manager.navigateToFolder(folder("folder_055", MID_PATH), rootScroll)
        manager.navigateToFolder(
            folder("sub_012", LEAF_PATH),
            FolderScrollPosition(firstVisiblePosition = MID_SCROLL_POS)
        )

        assertTrue(manager.navigateToDepth(0))
        assertEquals(MID_PATH, state.value.returnedFolderPath)
        val restore = state.value.pendingFolderScrollRestore
        assertNotNull(restore)
        assertEquals(ROOT_PATH, restore?.folderKey)
        assertEquals(ROOT_SCROLL_POS, restore?.position?.firstVisiblePosition)
        assertEquals(MID_PATH, restore?.position?.returnedFolderPath)
    }

    @Test
    fun reloadCurrentSubfolder_preservesSavedScrollAndReturnedFolder() {
        val state = rootState()
        val manager = createManager(state)
        val rootScroll = FolderScrollPosition(
            firstVisiblePosition = ROOT_SCROLL_POS,
            topOffsetPx = ROOT_SCROLL_OFFSET_PX,
            anchorPath = MID_PATH,
        )

        manager.navigateToFolder(folder("folder_055", MID_PATH), rootScroll)
        assertTrue(manager.navigateBack())

        manager.reloadCurrentSubfolder(ROOT_PATH)

        assertEquals(MID_PATH, state.value.returnedFolderPath)
        val restore = state.value.pendingFolderScrollRestore
        assertNotNull(restore)
        assertEquals(ROOT_PATH, restore?.folderKey)
        assertEquals(ROOT_SCROLL_POS, restore?.position?.firstVisiblePosition)
        assertEquals(MID_PATH, restore?.position?.returnedFolderPath)
    }

    @Test
    fun savedStateHandle_restoresScrollMapAndReturnedFolderAcrossRecreation() {
        val handle = SavedStateHandle()
        val firstState = rootState()
        val firstManager = createManager(firstState, handle)
        val rootScroll = FolderScrollPosition(
            firstVisiblePosition = ROOT_SCROLL_POS,
            topOffsetPx = ROOT_SCROLL_OFFSET_PX,
            anchorPath = MID_PATH,
        )

        firstManager.navigateToFolder(folder("folder_055", MID_PATH), rootScroll)
        assertTrue(firstManager.navigateBack())

        val recreatedState = rootState()
        val recreatedManager = createManager(recreatedState, handle)

        val saved = recreatedManager.getSavedScrollPosition(ROOT_PATH)
        assertNotNull(saved)
        assertEquals(ROOT_SCROLL_POS, saved?.firstVisiblePosition)
        assertEquals(ROOT_SCROLL_OFFSET_PX, saved?.topOffsetPx)
        assertEquals(MID_PATH, saved?.anchorPath)
        assertEquals(MID_PATH, saved?.returnedFolderPath)
        assertEquals(MID_PATH, recreatedState.value.returnedFolderPath)
    }

    @Test
    fun resolveScrollTarget_followsAnchorThenReturnedFolderThenClampedIndex() {
        val files = (0 until FOLDER_COUNT).map { index ->
            val label = index.toString().padStart(PAD_WIDTH, '0')
            folder("folder_$label", "$ROOT_PATH/folder_$label")
        }

        val exactAnchor = BrowseListSubmitManager.resolveScrollTarget(
            files = files,
            saved = FolderScrollPosition(
                firstVisiblePosition = ROOT_SCROLL_POS,
                topOffsetPx = ROOT_SCROLL_OFFSET_PX,
                anchorPath = "$ROOT_PATH/folder_055",
                returnedFolderPath = "$ROOT_PATH/folder_060",
            ),
        )
        assertEquals(ROOT_SCROLL_POS to ROOT_SCROLL_OFFSET_PX, exactAnchor)

        val shiftedAnchor = BrowseListSubmitManager.resolveScrollTarget(
            files = files,
            saved = FolderScrollPosition(
                firstVisiblePosition = SHIFTED_SAVED_INDEX,
                topOffsetPx = ROOT_SCROLL_OFFSET_PX,
                anchorPath = "$ROOT_PATH/folder_055",
                returnedFolderPath = "$ROOT_PATH/folder_060",
            ),
        )
        assertEquals(ROOT_SCROLL_POS to 0, shiftedAnchor)

        val deletedAnchor = BrowseListSubmitManager.resolveScrollTarget(
            files = files,
            saved = FolderScrollPosition(
                firstVisiblePosition = ROOT_SCROLL_POS,
                topOffsetPx = ROOT_SCROLL_OFFSET_PX,
                anchorPath = "$ROOT_PATH/deleted_anchor",
                returnedFolderPath = "$ROOT_PATH/folder_060",
            ),
        )
        assertEquals(RETURNED_INDEX to 0, deletedAnchor)

        val clampedFallback = BrowseListSubmitManager.resolveScrollTarget(
            files = files,
            saved = FolderScrollPosition(
                firstVisiblePosition = OVERFLOW_INDEX,
                topOffsetPx = ROOT_SCROLL_OFFSET_PX,
                anchorPath = "$ROOT_PATH/deleted_anchor",
                returnedFolderPath = "$ROOT_PATH/deleted_returned",
            ),
        )
        assertEquals((FOLDER_COUNT - 1) to 0, clampedFallback)
    }

    @Test
    fun captureScrollPosition_readsFirstVisibleOffsetAndAnchorPath() {
        val sampleFile = folder("folder_055", MID_PATH)
        val firstView = mockk<View>(relaxed = true)
        every { firstView.top } returns CHILD_TOP_PX
        val layoutManager = mockk<LinearLayoutManager>(relaxed = true)
        every { layoutManager.findFirstVisibleItemPosition() } returns ROOT_SCROLL_POS
        every { layoutManager.findViewByPosition(ROOT_SCROLL_POS) } returns firstView
        val recyclerView = mockk<RecyclerView>(relaxed = true)
        every { recyclerView.layoutManager } returns layoutManager
        every { recyclerView.paddingTop } returns RECYCLER_PADDING_TOP_PX
        val adapter = mockk<MediaFileAdapter>(relaxed = true)
        every { adapter.currentList } returns List(ROOT_SCROLL_POS) {
            folder("f_$it", "$ROOT_PATH/f_$it")
        } + sampleFile
        val manager = BrowseStateManager(
            recyclerView = recyclerView,
            adapter = adapter,
            callbacks = mockk(relaxed = true),
        )

        val captured = manager.captureScrollPosition()

        assertEquals(
            FolderScrollPosition(
                firstVisiblePosition = ROOT_SCROLL_POS,
                topOffsetPx = CHILD_TOP_PX - RECYCLER_PADDING_TOP_PX,
                anchorPath = MID_PATH,
            ),
            captured,
        )
    }

    private companion object {
        const val ROOT_PATH = "smb://szamedia/D"
        const val MID_PATH = "$ROOT_PATH/folder_055"
        const val LEAF_PATH = "$MID_PATH/sub_012"
        const val ROOT_SCROLL_POS = 55
        const val ROOT_SCROLL_OFFSET_PX = -18
        const val MID_SCROLL_POS = 12
        const val MID_SCROLL_OFFSET_PX = -6
        const val FOLDER_COUNT = 100
        const val PAD_WIDTH = 3
        const val SHIFTED_SAVED_INDEX = 40
        const val RETURNED_INDEX = 60
        const val OVERFLOW_INDEX = 250
        const val CHILD_TOP_PX = 14
        const val RECYCLER_PADDING_TOP_PX = 24
    }
}
