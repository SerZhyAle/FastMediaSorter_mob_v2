package com.sza.fastmediasorter.ui.browse.undo

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.UndoOperation
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.domain.usecase.ArchiveAccessResult
import com.sza.fastmediasorter.domain.usecase.ArchiveFilesUseCase
import com.sza.fastmediasorter.domain.usecase.ArchiveProgress
import com.sza.fastmediasorter.domain.usecase.CreateDirectoryUseCase
import com.sza.fastmediasorter.domain.usecase.CreateDrawingUseCase
import com.sza.fastmediasorter.domain.usecase.CreateTextNoteUseCase
import com.sza.fastmediasorter.domain.usecase.DeleteByFileSizeUseCase
import com.sza.fastmediasorter.domain.usecase.ExtractArchiveUseCase
import com.sza.fastmediasorter.domain.usecase.ExtractProgress
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.testing.withPinnedPoolDispatchers
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.managers.BrowseArchiveManager
import com.sza.fastmediasorter.ui.browse.managers.BrowseDeleteManager
import com.sza.fastmediasorter.ui.browse.managers.BrowseDialogHelper
import com.sza.fastmediasorter.ui.browse.managers.BrowseDirectoryOpsManager
import com.sza.fastmediasorter.ui.browse.managers.BrowseDrawingCreateManager
import com.sza.fastmediasorter.ui.browse.managers.BrowseFileOperationsManager
import com.sza.fastmediasorter.ui.browse.managers.BrowseRenameDialogManager
import com.sza.fastmediasorter.ui.browse.managers.BrowseTextNoteCreateManager
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferCoordinator
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferTerminalEvent
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies that Undo always acts on the user's latest file operation on the Browse screen:
 * single-file rename records its own RENAME undo (replacing any prior COPY), and every
 * non-undoable Browse file operation clears any stale undo record.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowseUndoAfterOperationsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val context = mockk<Context>(relaxed = true)
    private lateinit var undoCallbacks: RecordingUndoCallbacks
    private lateinit var undoManager: BrowseUndoManager

    private class RecordingUndoCallbacks : BrowseUndoManager.UndoCallbacks {
        val renamedBack = mutableListOf<Pair<String, String>>()

        override suspend fun addFilesToList(files: List<MediaFile>) = Unit
        override suspend fun reloadFileList() = Unit
        override fun createMediaFileFromFile(file: File): MediaFile = MediaFile(
            name = file.name,
            path = file.absolutePath,
            type = MediaType.IMAGE,
            size = 0L,
            createdDate = 0L
        )
        override fun showMessage(message: String) = Unit
        override fun showUndoToast(operationType: String) = Unit
        override fun showError(message: String, details: String?, exception: Throwable?) = Unit
        override suspend fun renameViaFileOperation(currentPath: String, originalName: String): Boolean {
            renamedBack.add(currentPath to originalName)
            return true
        }
        override suspend fun enqueueDirectoryUndoTransfer(
            treePaths: List<String>,
            destinationParent: String
        ): Boolean = false
        override suspend fun deleteDirectoryTrees(treePaths: List<String>): Int = 0
        override suspend fun confirmDestructiveUndo(treeCount: Int): Boolean = true
    }

    private class NoopStatsSink : StatsSink {
        override fun record(event: StatsEvent) = Unit
        override suspend fun flushNow() = Unit
    }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry

        init {
            registry.currentState = Lifecycle.State.RESUMED
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        undoCallbacks = RecordingUndoCallbacks()
        undoManager = BrowseUndoManager(
            context = context,
            callbacks = undoCallbacks,
            statsSink = NoopStatsSink(),
            fileOperationUseCase = mockk<FileOperationUseCase>(relaxed = true)
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun seedPriorCopyUndo(): Pair<File, File> {
        // Seeded again after every operation of a test, so the copies are (re)written, not created once.
        val copyOne = File(tempFolder.root, "copied_photo_1.jpg").apply { writeText("photo1") }
        val copyTwo = File(tempFolder.root, "copied_photo_2.jpg").apply { writeText("photo2") }
        undoManager.saveOperation(
            UndoOperation(
                type = FileOperationType.COPY,
                sourceFiles = listOf("/src/photo_1.jpg", "/src/photo_2.jpg"),
                destinationFolder = tempFolder.root.absolutePath,
                copiedFiles = listOf(copyOne.absolutePath, copyTwo.absolutePath)
            )
        )
        assertEquals(FileOperationType.COPY, undoManager.undoState.value.lastOperation?.type)
        return copyOne to copyTwo
    }

    private fun localResource(): MediaResource = MediaResource(
        id = 1L,
        name = "Local",
        path = tempFolder.root.absolutePath,
        type = ResourceType.LOCAL
    )

    private fun mediaFile(
        name: String,
        path: String = File(tempFolder.root, name).absolutePath,
        type: MediaType = MediaType.IMAGE,
    ): MediaFile =
        MediaFile(
            name = name,
            path = path,
            type = type,
            size = 10L,
            createdDate = 0L
        )

    @Test
    fun copyThenSingleRenameThenUndo_restoresOriginalNameAndKeepsCopiedFiles() = runTest(testDispatcher) {
        val (copyOne, copyTwo) = seedPriorCopyUndo()
        val lifecycleOwner = TestLifecycleOwner()
        val dialogCallbacks = mockk<BrowseDialogHelper.DialogCallbacks>(relaxed = true)
        every { dialogCallbacks.getLifecycleOwner() } returns lifecycleOwner
        every { dialogCallbacks.saveUndoOperation(any()) } answers {
            undoManager.saveOperation(firstArg())
        }

        val renameManager = BrowseRenameDialogManager(
            activity = mockk<AppCompatActivity>(relaxed = true),
            callbacks = dialogCallbacks
        )
        val originalFile = mediaFile("before.jpg")
        val renamedFile = File(tempFolder.root, "after.jpg")

        renameManager.onSingleRenameCompleted(
            mediaFile = originalFile,
            originalName = "before.jpg",
            oldPath = originalFile.path,
            newFile = renamedFile
        )

        val currentUndo = undoManager.undoState.value.lastOperation
        assertNotNull(currentUndo)
        assertEquals(FileOperationType.RENAME, currentUndo?.type)
        assertEquals(listOf(renamedFile.absolutePath to "before.jpg"), currentUndo?.oldNames)

        val performed = undoManager.undoLastOperation()
        assertTrue(performed)
        assertEquals(listOf(renamedFile.absolutePath to "before.jpg"), undoCallbacks.renamedBack)
        assertTrue("First copied photo must stay on disk", copyOne.exists())
        assertTrue("Second copied photo must stay on disk", copyTwo.exists())
        assertNull(undoManager.undoState.value.lastOperation)
        advanceUntilIdle()
    }

    @Test
    fun clearOperation_dropsPriorCopyUndoWithoutTouchingCopiedFiles() = runTest(testDispatcher) {
        val (copyOne, copyTwo) = seedPriorCopyUndo()

        undoManager.clearOperation()

        assertNull(undoManager.undoState.value.lastOperation)
        assertNull(undoManager.undoState.value.undoOperationTimestamp)
        undoManager.undoLastOperation()
        assertTrue(copyOne.exists())
        assertTrue(copyTwo.exists())
    }

    @Test
    fun directoryCreateAndRename_clearPriorUndo() = runTest(testDispatcher) {
        val createDirUseCase = mockk<CreateDirectoryUseCase>()
        val unifiedHandler = mockk<UnifiedFileOperationHandler>()
        val resource = localResource()
        val stateFlow = MutableStateFlow(BrowseState(resource = resource, currentPath = resource.path))
        coEvery { createDirUseCase(any(), any(), any()) } returns Result.success("${resource.path}/NewFolder")
        coEvery {
            unifiedHandler.executeRenameDirectory(any(), any())
        } returns Result.success("${resource.path}/Renamed")

        val manager = BrowseDirectoryOpsManager(
            context = context,
            createDirectoryUseCase = createDirUseCase,
            unifiedFileOperationHandler = unifiedHandler,
            scope = this,
            ioDispatcher = testDispatcher,
            stateFlow = stateFlow,
            sendEvent = {},
            reloadResource = {},
            clearUndoOperation = { undoManager.clearOperation() }
        )

        seedPriorCopyUndo()
        manager.createFolder("NewFolder")
        advanceUntilIdle()
        assertNull("createFolder must clear prior undo", undoManager.undoState.value.lastOperation)

        seedPriorCopyUndo()
        manager.renameDirectory("${resource.path}/OldFolder", "Renamed")
        advanceUntilIdle()
        assertNull("renameDirectory must clear prior undo", undoManager.undoState.value.lastOperation)
    }

    @Test
    fun permanentDeleteOperations_clearPriorUndo() = runTest(testDispatcher) {
        val deleteBySizeUseCase = mockk<DeleteByFileSizeUseCase>()
        val resource = localResource()
        val target = mediaFile("large.jpg")
        val stateFlow = MutableStateFlow(
            BrowseState(
                resource = resource,
                currentPath = resource.path,
                mediaFiles = listOf(target),
                selectedFiles = setOf(target.path)
            )
        )
        coEvery { deleteBySizeUseCase.execute(any()) } returns FileOperationResult.Success(
            processedCount = 1,
            operation = mockk(relaxed = true)
        )

        val manager = BrowseDeleteManager(
            context = context,
            settingsRepository = mockk(relaxed = true),
            deleteByFileSizeUseCase = deleteBySizeUseCase,
            browseTransferCoordinator = mockk(relaxed = true),
            scope = this,
            ioDispatcher = testDispatcher,
            stateFlow = stateFlow,
            sendEvent = {},
            setLoading = {},
            clearSelection = {},
            removeFiles = {},
            reloadFiles = {},
            loadResource = {},
            clearUndoOperation = { undoManager.clearOperation() }
        )

        seedPriorCopyUndo()
        manager.onDeletePermissionGranted()
        assertNull("onDeletePermissionGranted must clear prior undo", undoManager.undoState.value.lastOperation)

        seedPriorCopyUndo()
        manager.executeBySizeDeleteConfirmed(listOf(target))
        advanceUntilIdle()
        assertNull("executeBySizeDeleteConfirmed must clear prior undo", undoManager.undoState.value.lastOperation)
    }

    @Test
    fun archiveAndExtractOperations_clearPriorUndo() = runTest(testDispatcher) {
        val archiveUseCase = mockk<ArchiveFilesUseCase>()
        val extractUseCase = mockk<ExtractArchiveUseCase>()
        val createDirUseCase = mockk<CreateDirectoryUseCase>()
        val resource = localResource()
        val zipFile = mediaFile("bundle.zip", type = MediaType.BINARY_ARCHIVE)
        val stateFlow = MutableStateFlow(
            BrowseState(
                resource = resource,
                currentPath = resource.path,
                selectedFiles = setOf(zipFile.path)
            )
        )
        every { archiveUseCase(any(), any(), any()) } returns flowOf(
            ArchiveProgress.Success(archivePath = "${resource.path}/out.zip", archivedCount = 1)
        )
        every { extractUseCase.validateArchiveAccess(any(), any()) } returns ArchiveAccessResult.Accessible
        coEvery { createDirUseCase(any(), any(), any()) } returns Result.success("${resource.path}/bundle")
        every { extractUseCase.invoke(any(), any(), any(), any()) } returns flowOf(
            ExtractProgress.Success(targetPath = "${resource.path}/bundle", extractedCount = 1)
        )

        val manager = BrowseArchiveManager(
            context = context,
            archiveFilesUseCase = archiveUseCase,
            extractArchiveUseCase = extractUseCase,
            createDirectoryUseCase = createDirUseCase,
            scope = this,
            ioDispatcher = testDispatcher,
            stateFlow = stateFlow,
            updateState = {},
            sendEvent = {},
            clearSelection = {},
            reloadFiles = {}
        ).apply {
            clearUndoOperation = { undoManager.clearOperation() }
        }

        seedPriorCopyUndo()
        manager.archiveSelectedFiles("out", resource.path)
        advanceUntilIdle()
        assertNull("archiveSelectedFiles must clear prior undo", undoManager.undoState.value.lastOperation)

        // The extraction probes its target folder on a hard-coded IO pool.
        withPinnedPoolDispatchers(testDispatcher) {
            seedPriorCopyUndo()
            manager.extractArchive(zipFile)
            advanceUntilIdle()
            assertNull("extractArchive must clear prior undo", undoManager.undoState.value.lastOperation)
        }
    }

    @Test
    fun drawingAndTextNoteCreateOperations_clearPriorUndo() = runTest(testDispatcher) {
        val createDrawingUseCase = mockk<CreateDrawingUseCase>()
        val createTextNoteUseCase = mockk<CreateTextNoteUseCase>()
        val resource = localResource()
        val stateFlow = MutableStateFlow(BrowseState(resource = resource, currentPath = resource.path))
        coEvery { createDrawingUseCase(any(), any(), any(), any()) } returns Result.success("${resource.path}/draw.png")
        coEvery { createTextNoteUseCase(any(), any(), any()) } returns Result.success("${resource.path}/note.txt")

        val drawingManager = BrowseDrawingCreateManager(
            context = context,
            createDrawingUseCase = createDrawingUseCase,
            scope = this,
            ioDispatcher = testDispatcher,
            stateFlow = stateFlow,
            sendEvent = {},
            notifyCreatedForOpen = {},
            clearUndoOperation = { undoManager.clearOperation() }
        )
        val textNoteManager = BrowseTextNoteCreateManager(
            context = context,
            createTextNoteUseCase = createTextNoteUseCase,
            scope = this,
            ioDispatcher = testDispatcher,
            stateFlow = stateFlow,
            sendEvent = {},
            reloadResource = {},
            notifyCreatedForOpen = {},
            clearUndoOperation = { undoManager.clearOperation() }
        )

        seedPriorCopyUndo()
        drawingManager.createDrawing("draw", 1L)
        advanceUntilIdle()
        assertNull("createDrawing must clear prior undo", undoManager.undoState.value.lastOperation)

        seedPriorCopyUndo()
        textNoteManager.createTextNote("note")
        advanceUntilIdle()
        assertNull("createTextNote must clear prior undo", undoManager.undoState.value.lastOperation)
    }

    @Test
    fun transferTerminalEventsWithoutUndo_clearPriorUndo() = runTest(testDispatcher) {
        val callbacks = mockk<BrowseFileOperationsManager.FileOperationCallbacks>(relaxed = true)
        every { callbacks.saveUndoOperation(any()) } answers { undoManager.saveOperation(firstArg()) }
        every { callbacks.clearUndoOperation() } answers { undoManager.clearOperation() }

        val manager = createFileOperationsManager(this, callbacks)

        seedPriorCopyUndo()
        manager.handleTerminalEvent(
            event = BrowseFileTransferTerminalEvent.Success(
                workId = "w1",
                operationType = FileOperationType.DELETE,
                processedCount = 1,
                skippedCount = 0,
                skippedNames = emptyList(),
                destinationName = "Local",
                undoOperation = null,
                softDeleteFallbackCount = 0
            ),
            clearStoredMirror = false
        )
        assertNull("Success without undoOperation must clear prior undo", undoManager.undoState.value.lastOperation)

        seedPriorCopyUndo()
        manager.handleTerminalEvent(
            event = BrowseFileTransferTerminalEvent.PartialSuccess(
                workId = "w2",
                operationType = FileOperationType.MOVE,
                processedCount = 1,
                failedCount = 1,
                skippedCount = 0,
                skippedNames = emptyList(),
                details = "err",
                destinationName = "Local",
                undoOperation = null,
                softDeleteFallbackCount = 0,
                hostKeyExpected = null,
                hostKeyActual = null
            ),
            clearStoredMirror = false
        )
        assertNull(
            "PartialSuccess without undoOperation must clear prior undo",
            undoManager.undoState.value.lastOperation
        )

        seedPriorCopyUndo()
        manager.handleTerminalEvent(
            event = BrowseFileTransferTerminalEvent.Cancelled(
                workId = "w3",
                operationType = FileOperationType.COPY
            ),
            clearStoredMirror = false
        )
        assertNull("Cancelled transfer must clear prior undo", undoManager.undoState.value.lastOperation)

        // The done toast after a partial copy has no framework behind it on the plain JVM.
        mockkStatic(Toast::class)
        every { Toast.makeText(any(), any<CharSequence>(), any()) } returns mockk(relaxed = true)
        try {
            seedPriorCopyUndo()
            manager.handlePathOperationResult(
                operationType = FileOperationType.COPY,
                sourceFiles = listOf(File("/src/a.jpg")),
                destinationPath = tempFolder.root.absolutePath,
                result = FileOperationResult.PartialSuccess(
                    processedCount = 1,
                    failedCount = 1,
                    errors = listOf("err")
                )
            )
            assertNull(
                "PartialSuccess path operation must clear prior undo",
                undoManager.undoState.value.lastOperation,
            )
        } finally {
            unmockkStatic(Toast::class)
        }
    }

    private fun createFileOperationsManager(
        scope: TestScope,
        callbacks: BrowseFileOperationsManager.FileOperationCallbacks
    ): BrowseFileOperationsManager {
        val coordinator = mockk<BrowseFileTransferCoordinator>(relaxed = true)
        return BrowseFileOperationsManager(
            context = context,
            coroutineScope = scope,
            lifecycleOwner = TestLifecycleOwner(),
            fileOperationUseCase = mockk(relaxed = true),
            getDestinationsUseCase = mockk(relaxed = true),
            browseTransferCoordinator = coordinator,
            sendToMenuManager = mockk(relaxed = true),
            dirOperationHandler = mockk(relaxed = true),
            callbacks = callbacks
        )
    }
}
