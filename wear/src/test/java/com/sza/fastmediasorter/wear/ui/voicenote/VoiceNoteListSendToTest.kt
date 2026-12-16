package com.sza.fastmediasorter.wear.ui.voicenote

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.webkit.MimeTypeMap
import com.sza.fastmediasorter.wear.data.files.WearMediaStoreFileWriter
import com.sza.fastmediasorter.wear.data.repository.WearSendToReceiverCatalogRepository
import com.sza.fastmediasorter.wear.domain.files.WearFileCapabilityPolicy
import com.sza.fastmediasorter.wear.domain.model.VoiceNote
import com.sza.fastmediasorter.wear.domain.model.VoiceNoteDeliveryState
import com.sza.fastmediasorter.wear.domain.model.WearFileOperation
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationKind
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationOutcome
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationResult
import com.sza.fastmediasorter.wear.domain.model.WearSendToReceiverEntry
import com.sza.fastmediasorter.wear.domain.repository.VoiceNoteRepository
import com.sza.fastmediasorter.wear.domain.usecase.PerformWearFileOperationUseCase
import com.sza.fastmediasorter.wear.domain.usecase.SendVoiceNoteUseCase
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * FMSAND-5670: verifies that a voice note exposes "Send to.." in its action menu, updates reactively
 * when receivers load, opens the receiver picker, and delegates to [PerformWearFileOperationUseCase].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceNoteListSendToTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val notesFlow = MutableStateFlow(listOf(sampleNote()))
    private val receiversFlow = MutableStateFlow<List<WearSendToReceiverEntry>>(emptyList())

    private lateinit var context: Context
    private lateinit var noteRepository: VoiceNoteRepository
    private lateinit var sendVoiceNote: SendVoiceNoteUseCase
    private lateinit var capabilityPolicy: WearFileCapabilityPolicy
    private lateinit var mediaStoreWriter: WearMediaStoreFileWriter
    private lateinit var performFileOperation: PerformWearFileOperationUseCase
    private lateinit var sendToReceivers: WearSendToReceiverCatalogRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockkStatic(Uri::class)
        every { Uri.fromFile(any()) } returns mockk(relaxed = true)
        every { Uri.parse(any()) } returns mockk(relaxed = true)
        mockkStatic(MimeTypeMap::class)
        val mimeTypeMap: MimeTypeMap = mockk()
        every { MimeTypeMap.getSingleton() } returns mimeTypeMap
        every { mimeTypeMap.getMimeTypeFromExtension("m4a") } returns "audio/mp4"

        val prefs = mockk<SharedPreferences>(relaxed = true) {
            every { getBoolean(any(), any()) } returns false
        }
        context = mockk(relaxed = true) {
            every { getSharedPreferences(any(), any()) } returns prefs
        }
        noteRepository = mockk(relaxed = true) {
            every { observeNotes() } returns notesFlow
        }
        sendVoiceNote = mockk(relaxed = true)
        capabilityPolicy = mockk {
            every { allowedOperations(any(), false) } returns setOf(
                WearFileOperationKind.SEND_TO_RECEIVER,
                WearFileOperationKind.SEND_TO_PHONE,
                WearFileOperationKind.MOVE_TO_PHONE,
                WearFileOperationKind.RENAME,
                WearFileOperationKind.DELETE
            )
        }
        mediaStoreWriter = mockk(relaxed = true)
        performFileOperation = mockk()
        sendToReceivers = mockk {
            every { observe() } returns receiversFlow
        }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkStatic(Uri::class)
        unmockkStatic(MimeTypeMap::class)
    }

    private fun createViewModel(): VoiceNoteListViewModel = VoiceNoteListViewModel(
        context = context,
        noteRepository = noteRepository,
        sendVoiceNote = sendVoiceNote,
        capabilityPolicy = capabilityPolicy,
        mediaStoreWriter = mediaStoreWriter,
        performFileOperation = performFileOperation,
        sendToReceiversRepository = sendToReceivers
    )

    @Test
    fun `openActions updates SEND_TO_RECEIVER reactively when server clipboard receiver arrives`() =
        runTest(testDispatcher) {
            val viewModel = createViewModel()
            backgroundScope.launch(testDispatcher) { viewModel.uiState.collect {} }

            viewModel.openActions(sampleNote())
            val initialActions = viewModel.uiState.first { it.actions != null }.actions!!
            assertFalse(WearFileOperationKind.SEND_TO_RECEIVER in initialActions.allowed)
            assertFalse(WearFileOperationKind.MOVE_TO_PHONE in initialActions.allowed)

            receiversFlow.value = listOf(serverClipboardReceiver(), phoneImageOnlyReceiver())
            val updatedActions = viewModel.uiState.first {
                it.actions?.allowed?.contains(WearFileOperationKind.SEND_TO_RECEIVER) == true
            }.actions!!
            assertEquals(
                listOf(WearSendToReceiverCatalogRepository.SERVER_CLIPBOARD_RECEIVER_ID),
                updatedActions.receivers.map { it.id }
            )
        }

    @Test
    fun `openSendTo closes actions and sendToReceiver runs operation and clears on dismiss`() =
        runTest(testDispatcher) {
            receiversFlow.value = listOf(serverClipboardReceiver())
            val expectedResult = WearFileOperationResult(
                fileName = FILE_NAME,
                outcome = WearFileOperationOutcome.SENT_TO_SERVER_CLIPBOARD
            )
            every {
                performFileOperation(
                    files = any(),
                    operation = WearFileOperation.SendToReceiver(
                        WearSendToReceiverCatalogRepository.SERVER_CLIPBOARD_RECEIVER_ID
                    ),
                    isNetworkSource = false
                )
            } returns flowOf(expectedResult)

            val viewModel = createViewModel()
            backgroundScope.launch(testDispatcher) { viewModel.uiState.collect {} }

            viewModel.openActions(sampleNote())
            val actions = viewModel.uiState.first { it.actions != null }.actions!!
            viewModel.openSendTo(actions)

            // openActions resumes from Dispatchers.IO, so this body can run nested in that thread's unconfined
            // event loop, where uiState's combine and the operation launch are queued: wait, never read .value.
            val opened = viewModel.uiState.first { it.sendTo != null }
            assertNull(opened.actions)
            val sendTo = opened.sendTo
            assertNotNull(sendTo)
            assertEquals(
                listOf(WearSendToReceiverCatalogRepository.SERVER_CLIPBOARD_RECEIVER_ID),
                sendTo!!.receivers.map { it.id }
            )

            viewModel.sendToReceiver(sendTo.file, WearSendToReceiverCatalogRepository.SERVER_CLIPBOARD_RECEIVER_ID)

            viewModel.uiState.first { it.sendTo == null }
            val finished = viewModel.operationRun.first { !it.running && it.results.isNotEmpty() }
            assertEquals(listOf(expectedResult), finished.results)
            verify(exactly = 1) {
                performFileOperation(
                    files = listOf(sendTo.file),
                    operation = WearFileOperation.SendToReceiver(
                        WearSendToReceiverCatalogRepository.SERVER_CLIPBOARD_RECEIVER_ID
                    ),
                    isNetworkSource = false
                )
            }

            viewModel.dismissOperationResults()
            assertTrue(viewModel.operationRun.value.isIdle)
        }

    private fun serverClipboardReceiver() = WearSendToReceiverEntry(
        id = WearSendToReceiverCatalogRepository.SERVER_CLIPBOARD_RECEIVER_ID,
        title = "Clipboard on the server",
        servedOnWatch = true,
        applicableTypes = null,
        batchCapable = false
    )

    private fun phoneImageOnlyReceiver() = WearSendToReceiverEntry(
        id = "com.example/.ImageOnly",
        title = "Image App",
        servedOnWatch = false,
        applicableTypes = listOf("image"),
        batchCapable = false
    )

    private fun sampleNote() = VoiceNote(
        id = NOTE_ID,
        fileName = FILE_NAME,
        absolutePath = "/data/voice_notes/$FILE_NAME",
        createdAtMillis = CREATED_AT_MILLIS,
        durationMillis = DURATION_MILLIS,
        sizeBytes = SIZE_BYTES,
        deliveryState = VoiceNoteDeliveryState.LOCAL_ONLY,
        publishedAddress = null
    )

    private companion object {
        const val NOTE_ID = 11L
        const val FILE_NAME = "audio_261215_154430.m4a"
        const val CREATED_AT_MILLIS = 1_765_813_470_000L
        const val DURATION_MILLIS = 4_200L
        const val SIZE_BYTES = 32_768L
    }
}
