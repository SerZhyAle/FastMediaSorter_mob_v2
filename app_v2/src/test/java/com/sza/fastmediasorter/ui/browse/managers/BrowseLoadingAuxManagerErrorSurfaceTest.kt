package com.sza.fastmediasorter.ui.browse.managers

import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.data.network.exceptions.NetworkHostKeyChangedException
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.FolderUnavailableException
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.testing.createMediaFile
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.ui.browse.BrowseEvent
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.BrowseUnreachableState
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext

/** Which surface tells the user about a failed load: the centred error state, or a short event as well. */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowseLoadingAuxManagerErrorSurfaceTest {

    private val folder = createMediaResource(id = RESOURCE_ID, path = FOLDER_PATH)
    private val listedFiles = listOf(createMediaFile(path = "$FOLDER_PATH/a.jpg"))
    private val state = MutableStateFlow(BrowseState(resource = folder))
    private val events = mutableListOf<BrowseEvent>()
    private val handledErrors = mutableListOf<Throwable>()
    private var settings = AppSettings()

    @Before
    fun watchSharedCache() {
        mockkObject(MediaFilesCacheManager)
        every { MediaFilesCacheManager.setCachedList(any(), any()) } just Runs
    }

    @After
    fun releaseSharedCache() {
        unmockkObject(MediaFilesCacheManager)
    }

    private fun TestScope.failLoading(error: Throwable, files: List<MediaFile> = emptyList()) {
        state.value = state.value.copy(mediaFiles = files)
        BrowseLoadingAuxManager(
            context = mockk(relaxed = true),
            updateResourceUseCase = mockk(relaxed = true),
            cachedMediaMetadataExtractor = mockk(relaxed = true),
            cachedFileListRepository = mockk(relaxed = true),
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            exceptionHandler = EmptyCoroutineContext,
            stateFlow = state,
            updateState = { update -> state.value = update(state.value) },
            sendEvent = { events += it },
            setLoading = {},
            getSettings = { settings },
            resourceId = RESOURCE_ID,
            onHandleError = { handledErrors += it },
            getDeadCompanionRecoveryChannels = mockk(relaxed = true),
        ).handleLoadingError(folder, error)
        advanceUntilIdle()
    }

    @Test
    fun `a lost root folder is explained only by the error state`() = runTest {
        val error = FolderUnavailableException(FOLDER_PATH)

        failLoading(error, listedFiles)

        assertTrue(events.isEmpty())
        assertEquals(listOf<Throwable>(error), handledErrors)
    }

    @Test
    fun `a lost sub-folder is explained only by the error state`() = runTest {
        val error = FolderUnavailableException("$FOLDER_PATH/sub")

        failLoading(error, listedFiles)

        assertTrue(events.isEmpty())
        assertEquals(listOf<Throwable>(error), handledErrors)
    }

    @Test
    fun `a generic failure on an empty list sends no event`() = runTest {
        failLoading(IOException("STATUS_OBJECT_PATH_NOT_FOUND"))

        assertTrue(events.isEmpty())
    }

    @Test
    fun `a generic failure over a visible list sends the event, because no error state shows`() = runTest {
        failLoading(IOException("STATUS_OBJECT_PATH_NOT_FOUND"), listedFiles)

        assertTrue(events.single() is BrowseEvent.ShowError)
    }

    @Test
    fun `a changed host key keeps its event for the re-pin dialog`() = runTest {
        failLoading(NetworkHostKeyChangedException())

        assertTrue(events.single() is BrowseEvent.ShowError)
    }

    @Test
    fun `detailed errors still open the dialog on an empty list`() = runTest {
        settings = AppSettings(showDetailedErrors = true)

        failLoading(FolderUnavailableException("$FOLDER_PATH/sub"), listedFiles)

        assertTrue(events.single() is BrowseEvent.ShowError)
    }

    @Test
    fun `an older unreachable message does not replace the current one`() = runTest {
        state.value = state.value.copy(unreachableState = BrowseUnreachableState(message = "older failure"))

        failLoading(FolderUnavailableException("$FOLDER_PATH/sub"), listedFiles)

        assertNull(state.value.unreachableState)
    }

    @Test
    fun `the files of a lost folder are not cached again`() = runTest {
        failLoading(FolderUnavailableException(FOLDER_PATH), listedFiles)

        verify(exactly = 0) { MediaFilesCacheManager.setCachedList(any(), any()) }
    }

    @Test
    fun `the files of an unreachable source stay cached`() = runTest {
        failLoading(IOException("Connection timed out"), listedFiles)

        verify(exactly = 1) { MediaFilesCacheManager.setCachedList(RESOURCE_ID, listedFiles) }
        assertTrue(events.isEmpty())
    }

    private companion object {
        const val RESOURCE_ID = 5_924L
        const val FOLDER_PATH = "/storage/emulated/0/Gone"
    }
}
