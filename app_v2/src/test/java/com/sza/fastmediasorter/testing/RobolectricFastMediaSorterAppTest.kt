package com.sza.fastmediasorter.testing

import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * S5233: a test installs its Main dispatcher in `@Before`, so no start-up coroutine of the booted
 * application may still be alive by then.
 */
@RunWith(RobolectricTestRunner::class)
class RobolectricFastMediaSorterAppTest {

    @Test
    fun `no start-up coroutine is alive when a test begins`() {
        val running = application().backgroundScopes.flatMap { it.coroutineContext.job.children.toList() }

        assertEquals(emptyList<Job>(), running)
    }

    @Test
    fun `app scopes stay usable after start-up work is stopped`() {
        assertTrue(application().backgroundScopes.all { it.isActive })
    }

    private fun application() = RuntimeEnvironment.getApplication() as RobolectricFastMediaSorterApp
}
