package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.ui.browse.BrowseState
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowseDirectoryOpsManagerTest {

    private val testDispatcher = StandardTestDispatcher()
    private val handler = mockk<UnifiedFileOperationHandler>()
    private val context = mockk<Context>(relaxed = true)
    private var renamedCalls = 0

    @Before
    fun setUp() = Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `a renamed folder reports the rename so the selection can be dropped`() = runTest(testDispatcher) {
        coEvery { handler.executeRenameDirectory(any(), any()) } returns Result.success("/root/new")

        createManager(this).renameDirectory("/root/old", "new") { renamedCalls++ }
        advanceUntilIdle()

        assertEquals(1, renamedCalls)
    }

    @Test
    fun `a failed folder rename keeps the folder selected`() = runTest(testDispatcher) {
        coEvery { handler.executeRenameDirectory(any(), any()) } returns Result.failure(IllegalStateException())

        createManager(this).renameDirectory("/root/old", "new") { renamedCalls++ }
        advanceUntilIdle()

        assertEquals(0, renamedCalls)
    }

    private fun createManager(scope: kotlinx.coroutines.CoroutineScope) = BrowseDirectoryOpsManager(
        context = context,
        createDirectoryUseCase = mockk(),
        unifiedFileOperationHandler = handler,
        scope = scope,
        ioDispatcher = testDispatcher,
        stateFlow = MutableStateFlow(BrowseState()),
        sendEvent = {},
        reloadResource = {}
    )
}
