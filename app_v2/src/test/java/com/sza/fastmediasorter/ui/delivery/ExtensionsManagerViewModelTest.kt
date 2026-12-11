package com.sza.fastmediasorter.ui.delivery

import com.sza.fastmediasorter.domain.delivery.DeliverableInventory
import com.sza.fastmediasorter.domain.delivery.DownloadProgress
import com.sza.fastmediasorter.domain.delivery.ExtensionItem
import com.sza.fastmediasorter.domain.delivery.ExtensionSection
import com.sza.fastmediasorter.domain.delivery.ExtensionStatus
import com.sza.fastmediasorter.domain.ocr.OcrModelTier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExtensionsManagerViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `cancelDownload stops active download flow and calls inventory cancelDownload`() = runTest(testDispatcher) {
        val status = MutableStateFlow<ExtensionStatus>(ExtensionStatus.NotInstalled)
        val item = sampleLanguageItem(status)
        var downloadCancelled = false
        var cancelCalls = 0
        val inventory = object : DeliverableInventory {
            override fun getExtensions(): List<ExtensionItem> = listOf(item)
            override fun download(item: ExtensionItem): Flow<DownloadProgress> = flow {
                status.value = ExtensionStatus.Downloading(25)
                emit(DownloadProgress.Running(25, 0L, 100L))
                try {
                    awaitCancellation()
                } finally {
                    downloadCancelled = true
                    status.value = ExtensionStatus.NotInstalled
                }
            }
            override suspend fun cancelDownload(item: ExtensionItem) {
                cancelCalls++
                if (status.value is ExtensionStatus.Downloading) {
                    status.value = ExtensionStatus.NotInstalled
                }
            }
            override suspend fun uninstall(item: ExtensionItem) = Unit
        }

        val viewModel = ExtensionsManagerViewModel(inventory)
        viewModel.download(item)
        advanceUntilIdle()
        assertTrue(status.value is ExtensionStatus.Downloading)

        viewModel.cancelDownload(item)
        advanceUntilIdle()

        assertTrue(downloadCancelled)
        assertEquals(1, cancelCalls)
        assertEquals(ExtensionStatus.NotInstalled, status.value)
    }

    @Test
    fun `retry after cancelDownload waits for cancellation cleanup before restarting`() = runTest(testDispatcher) {
        val status = MutableStateFlow<ExtensionStatus>(ExtensionStatus.NotInstalled)
        val item = sampleLanguageItem(status)
        val events = mutableListOf<String>()
        val allowCancelFinish = CompletableDeferred<Unit>()
        var attempts = 0
        val inventory = object : DeliverableInventory {
            override fun getExtensions(): List<ExtensionItem> = listOf(item)
            override fun download(item: ExtensionItem): Flow<DownloadProgress> = flow {
                attempts++
                val attempt = attempts
                events.add("start-$attempt")
                if (attempt == 1) {
                    status.value = ExtensionStatus.Downloading(10)
                    awaitCancellation()
                } else {
                    status.value = ExtensionStatus.Installed
                    emit(DownloadProgress.Installed)
                }
            }
            override suspend fun cancelDownload(item: ExtensionItem) {
                events.add("cancel-begin")
                allowCancelFinish.await()
                events.add("cancel-end")
            }
            override suspend fun uninstall(item: ExtensionItem) = Unit
        }

        val viewModel = ExtensionsManagerViewModel(inventory)
        viewModel.download(item)
        advanceUntilIdle()

        viewModel.cancelDownload(item)
        viewModel.download(item)
        advanceUntilIdle()
        assertEquals(listOf("start-1", "cancel-begin"), events)

        allowCancelFinish.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("start-1", "cancel-begin", "cancel-end", "start-2"), events)
        assertEquals(ExtensionStatus.Installed, status.value)
    }

    private fun sampleLanguageItem(status: MutableStateFlow<ExtensionStatus>): ExtensionItem.LanguageData =
        ExtensionItem.LanguageData(
            id = "lang_ocr_rus_fast",
            languageCode = "rus",
            tier = OcrModelTier.FAST,
            displayName = "Russian - fast",
            displayNameRes = 0,
            descriptionRes = 0,
            sizeLabel = "4 MB",
            section = ExtensionSection.OCR,
            statusFlow = status
        )
}
