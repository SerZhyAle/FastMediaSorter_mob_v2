package com.sza.fastmediasorter.wear.ui.browse

import com.sza.fastmediasorter.wear.data.repository.WearSendToReceiverCatalogRepository
import com.sza.fastmediasorter.wear.domain.files.WearFdSecUseCase
import com.sza.fastmediasorter.wear.domain.files.WearFileCapabilityPolicy
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationKind
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearSendToReceiverEntry
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.usecase.PerformWearFileOperationUseCase
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val FIRST_ID = 1L
private const val SECOND_ID = 2L
private const val THIRD_ID = 3L
private const val FOURTH_ID = 4L
private const val SAMPLE_SIZE = 1024L
private const val SAMPLE_DATE = 1_700_000_000L

@OptIn(ExperimentalCoroutinesApi::class)
class BrowseFileOperationsManagerSelectionTest {

    private val capabilityPolicy: WearFileCapabilityPolicy = mockk()
    private val performFileOperation: PerformWearFileOperationUseCase = mockk(relaxed = true)
    private val sendToReceivers: WearSendToReceiverCatalogRepository = mockk()
    private val preferences: WearPreferencesRepository = mockk()

    private val firstFile = mediaFile(FIRST_ID, "photo_1.jpg")
    private val secondFile = mediaFile(SECOND_ID, "photo_2.jpg")
    private val thirdFile = mediaFile(THIRD_ID, "photo_3.jpg")
    private val ineligibleFile = mediaFile(FOURTH_ID, "readonly.jpg")

    private val eligibleOps = setOf(
        WearFileOperationKind.SEND_TO_PHONE,
        WearFileOperationKind.DELETE
    )

    @Before
    fun setUp() {
        every { sendToReceivers.observe() } returns MutableStateFlow(emptyList())
        every { preferences.fileDoOperationsEnabled } returns flowOf(false)
        every { capabilityPolicy.allowedOperations(any(), any()) } returns eligibleOps
        every { capabilityPolicy.allowedOperations(ineligibleFile, any()) } returns emptySet()
    }

    private fun createManager(
        files: List<WearMediaFile> = listOf(firstFile, secondFile, thirdFile, ineligibleFile)
    ): BrowseFileOperationsManager {
        val manager = BrowseFileOperationsManager(
            capabilityPolicy = capabilityPolicy,
            performFileOperation = performFileOperation,
            sendToReceiversRepository = sendToReceivers,
            preferences = preferences,
            fdSec = WearFdSecUseCase(),
            context = mockk(relaxed = true)
        )
        manager.bind(
            scope = TestScope(),
            displayedFiles = MutableStateFlow(files),
            isNetworkSource = { false },
            networkSourceId = { null },
            onListInvalidated = {}
        )
        return manager
    }

    private fun mediaFile(id: Long, name: String) = WearMediaFile(
        id = id,
        name = name,
        uri = mockk(relaxed = true),
        mimeType = "image/jpeg",
        size = SAMPLE_SIZE,
        dateModified = SAMPLE_DATE,
        duration = 0L
    )

    @Test
    fun `enterSelection on empty selection selects single eligible file`() {
        val manager = createManager()

        manager.enterSelection(firstFile)

        assertEquals(setOf(FIRST_ID), manager.selectedFileIds.value)
    }

    @Test
    fun `toggleSelection adds more files and removes already selected file`() {
        val manager = createManager()

        manager.enterSelection(firstFile)
        manager.toggleSelection(secondFile)
        manager.toggleSelection(thirdFile)
        assertEquals(setOf(FIRST_ID, SECOND_ID, THIRD_ID), manager.selectedFileIds.value)

        manager.toggleSelection(secondFile)
        assertEquals(setOf(FIRST_ID, THIRD_ID), manager.selectedFileIds.value)
    }

    @Test
    fun `enterSelection preserves multi-selection when long-pressing already selected file`() {
        val manager = createManager()

        manager.enterSelection(firstFile)
        manager.toggleSelection(secondFile)
        manager.toggleSelection(thirdFile)

        manager.enterSelection(firstFile)

        assertEquals(setOf(FIRST_ID, SECOND_ID, THIRD_ID), manager.selectedFileIds.value)
    }

    @Test
    fun `enterSelection adds newly long-pressed file without dropping existing selection`() {
        val manager = createManager()

        manager.enterSelection(firstFile)
        manager.toggleSelection(secondFile)

        manager.enterSelection(thirdFile)

        assertEquals(setOf(FIRST_ID, SECOND_ID, THIRD_ID), manager.selectedFileIds.value)
    }

    @Test
    fun `enterSelection ignores file with no allowed operations`() {
        val manager = createManager()

        manager.enterSelection(ineligibleFile)
        assertEquals(emptySet<Long>(), manager.selectedFileIds.value)

        manager.enterSelection(firstFile)
        manager.enterSelection(ineligibleFile)
        assertEquals(setOf(FIRST_ID), manager.selectedFileIds.value)
    }

    @Test
    fun `selectAll selects every eligible file and clearFileSelection empties selection`() {
        val manager = createManager()

        manager.selectAll()
        assertEquals(setOf(FIRST_ID, SECOND_ID, THIRD_ID), manager.selectedFileIds.value)

        manager.clearFileSelection()
        assertEquals(emptySet<Long>(), manager.selectedFileIds.value)
    }

    @Test
    fun `allowedOperations re-evaluates when sendToReceivers emits after initial collect`() = runTest {
        val receiversFlow = MutableStateFlow<List<WearSendToReceiverEntry>>(emptyList())
        every { sendToReceivers.observe() } returns receiversFlow
        every { capabilityPolicy.allowedOperations(firstFile, any()) } answers {
            if (receiversFlow.value.isEmpty()) eligibleOps else eligibleOps + WearFileOperationKind.SEND_TO_RECEIVER
        }
        val manager = BrowseFileOperationsManager(
            capabilityPolicy = capabilityPolicy,
            performFileOperation = performFileOperation,
            sendToReceiversRepository = sendToReceivers,
            preferences = preferences,
            fdSec = WearFdSecUseCase(),
            context = mockk(relaxed = true)
        )
        manager.bind(
            scope = backgroundScope,
            displayedFiles = MutableStateFlow(listOf(firstFile)),
            isNetworkSource = { false },
            networkSourceId = { null },
            onListInvalidated = {}
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            manager.allowedOperations.collect {}
        }

        // stateIn shares on backgroundScope's StandardTestDispatcher, so each change needs runCurrent() to land.
        manager.enterSelection(firstFile)
        runCurrent()
        assertTrue(WearFileOperationKind.DELETE in manager.allowedOperations.value)
        assertFalse(WearFileOperationKind.SEND_TO_RECEIVER in manager.allowedOperations.value)

        receiversFlow.value = listOf(
            WearSendToReceiverEntry(
                id = WearSendToReceiverCatalogRepository.SERVER_CLIPBOARD_RECEIVER_ID,
                title = "Clipboard on the server",
                servedOnWatch = true
            )
        )
        runCurrent()
        assertTrue(WearFileOperationKind.SEND_TO_RECEIVER in manager.allowedOperations.value)
    }
}
