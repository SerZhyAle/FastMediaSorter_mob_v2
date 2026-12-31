package com.sza.fastmediasorter.ui.browse.managers

import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.TrackDriveScopeNoticeUseCase
import com.sza.fastmediasorter.testing.createMediaResource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowseDriveScopeNoticeManagerTest {

    private val trackNotice: TrackDriveScopeNoticeUseCase = mockk {
        coEvery { isOwed(any()) } returns true
        coEvery { acknowledge(any()) } returns Unit
    }
    private val driveFolder = createMediaResource(
        id = RESOURCE_ID,
        type = ResourceType.CLOUD,
        cloudProvider = CloudProvider.GOOGLE_DRIVE
    )
    private val emptyResource = MutableStateFlow<MediaResource?>(null)

    private fun TestScope.observingManager() =
        BrowseDriveScopeNoticeManager(trackNotice, backgroundScope).also {
            it.observe(emptyResource)
            runCurrent()
        }

    private fun TestScope.refreshIntoEmptyListing() {
        emptyResource.value = null
        runCurrent()
        emptyResource.value = driveFolder
        runCurrent()
    }

    @Test
    fun `a listing with files owes nothing`() = runTest {
        val manager = observingManager()

        assertFalse(manager.isDue.value)
        coVerify(exactly = 0) { trackNotice.isOwed(any()) }
    }

    @Test
    fun `an owed notice stays due through a refresh without a second check`() = runTest {
        val manager = observingManager()

        refreshIntoEmptyListing()
        assertTrue(manager.isDue.value)

        refreshIntoEmptyListing()
        assertTrue(manager.isDue.value)
        coVerify(exactly = 1) { trackNotice.isOwed(any()) }
    }

    @Test
    fun `the next empty listing is judged again, so signing in first does not lose the notice`() = runTest {
        coEvery { trackNotice.isOwed(any()) } returnsMany listOf(false, true)
        val manager = observingManager()

        refreshIntoEmptyListing()
        assertFalse(manager.isDue.value)

        refreshIntoEmptyListing()
        assertTrue(manager.isDue.value)
    }

    @Test
    fun `an acknowledged notice is stored and leaves the screen`() = runTest {
        val manager = observingManager()
        refreshIntoEmptyListing()

        manager.acknowledge(RESOURCE_ID)
        runCurrent()

        assertFalse(manager.isDue.value)
        coVerify(exactly = 1) { trackNotice.acknowledge(RESOURCE_ID) }
    }

    private companion object {
        const val RESOURCE_ID = 7L
    }
}
