package com.sza.fastmediasorter.ui.main.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.exchange.OpenLinkedDeviceFilesUseCase
import com.sza.fastmediasorter.ui.main.MainEvent
import com.sza.fastmediasorter.ui.main.MainState
import com.sza.fastmediasorter.ui.main.ResourceTab
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MainViewModelActionHelpersTest {

    @Test
    fun `unavailable outcome applies empty device-scoped filter and shows informative message`() = runTest {
        val deviceName = "Galaxy S21+"
        val expectedMessage = "Nothing is open on $deviceName right now."
        val context = mockk<Context> {
            every {
                getString(R.string.my_devices_files_not_open_for_device, deviceName)
            } returns expectedMessage
        }
        var currentState = MainState(
            activeResourceTab = ResourceTab.SMB,
            filterByType = setOf(ResourceType.SMB),
            filterByMediaType = setOf(MediaType.IMAGE),
            filterByName = "old",
            filterByResourceIds = null,
            filterByDeviceLabel = null,
        )
        var reloadCount = 0
        val events = mutableListOf<MainEvent>()

        applyLinkedDeviceFilesOutcome(
            context = context,
            outcome = OpenLinkedDeviceFilesUseCase.Outcome.Unavailable(deviceName),
            updateState = { reducer -> currentState = reducer(currentState) },
            reloadResources = { reloadCount += 1 },
            sendEvent = { event -> events += event },
        )

        assertEquals(ResourceTab.ALL, currentState.activeResourceTab)
        assertNull(currentState.filterByType)
        assertNull(currentState.filterByMediaType)
        assertNull(currentState.filterByName)
        assertEquals(emptySet<Long>(), currentState.filterByResourceIds)
        assertEquals(deviceName, currentState.filterByDeviceLabel)
        assertEquals(1, reloadCount)
        assertEquals(listOf(MainEvent.ShowMessage(expectedMessage)), events)
    }
}
