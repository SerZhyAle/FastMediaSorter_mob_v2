package com.sza.fastmediasorter.ui.common.helpers

import com.sza.fastmediasorter.core.ui.OneTimeHintStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OneTimeHintSessionTest {

    private class FakeOneTimeHintStore : OneTimeHintStore {
        private val dismissed = mutableSetOf<String>()

        override fun isDismissed(hintId: String): Boolean = hintId in dismissed

        override fun markDismissed(hintId: String) {
            dismissed.add(hintId)
        }

        override fun consumeFirstShow(hintId: String): Boolean {
            if (isDismissed(hintId)) return false
            markDismissed(hintId)
            return true
        }
    }

    @Test
    fun `first eligible show returns true and marks store dismissed`() {
        val store = FakeOneTimeHintStore()
        val session = OneTimeHintSession(store)

        assertTrue(session.shouldShow(OneTimeHintIds.MAIN_FIRST_STEP, eligible = true))
        assertTrue(store.isDismissed(OneTimeHintIds.MAIN_FIRST_STEP))
        assertTrue(session.isVisibleThisVisit(OneTimeHintIds.MAIN_FIRST_STEP))
    }

    @Test
    fun `repeated renders in the same visit keep hint visible`() {
        val store = FakeOneTimeHintStore()
        val session = OneTimeHintSession(store)

        assertTrue(session.shouldShow(OneTimeHintIds.EDIT_APP_LAUNCH_PANEL, eligible = true))
        assertTrue(session.shouldShow(OneTimeHintIds.EDIT_APP_LAUNCH_PANEL, eligible = true))
    }

    @Test
    fun `dismiss hides hint immediately and persists across visits`() {
        val store = FakeOneTimeHintStore()
        val firstVisit = OneTimeHintSession(store)

        assertTrue(firstVisit.shouldShow(OneTimeHintIds.SOS_OVERVIEW, eligible = true))
        firstVisit.dismiss(OneTimeHintIds.SOS_OVERVIEW)
        assertFalse(firstVisit.shouldShow(OneTimeHintIds.SOS_OVERVIEW, eligible = true))
        assertFalse(firstVisit.isVisibleThisVisit(OneTimeHintIds.SOS_OVERVIEW))

        val secondVisit = OneTimeHintSession(store)
        assertFalse(secondVisit.shouldShow(OneTimeHintIds.SOS_OVERVIEW, eligible = true))
    }

    @Test
    fun `fresh visit does not repeat hint even without explicit dismiss`() {
        val store = FakeOneTimeHintStore()
        val firstVisit = OneTimeHintSession(store)
        assertTrue(firstVisit.shouldShow(OneTimeHintIds.COMPANION_QR_SHARE, eligible = true))

        val secondVisit = OneTimeHintSession(store)
        assertFalse(secondVisit.shouldShow(OneTimeHintIds.COMPANION_QR_SHARE, eligible = true))
    }

    @Test
    fun `ineligible check does not consume one-time quota`() {
        val store = FakeOneTimeHintStore()
        val session = OneTimeHintSession(store)

        assertFalse(session.shouldShow(OneTimeHintIds.NETWORK_MONITOR_CHECK_RESOURCE, eligible = false))
        assertFalse(store.isDismissed(OneTimeHintIds.NETWORK_MONITOR_CHECK_RESOURCE))
        assertTrue(session.shouldShow(OneTimeHintIds.NETWORK_MONITOR_CHECK_RESOURCE, eligible = true))
    }

    @Test
    fun `distinct hint ids are tracked independently`() {
        val store = FakeOneTimeHintStore()
        val session = OneTimeHintSession(store)

        assertTrue(session.shouldShow(OneTimeHintIds.MAIN_DESTINATION_LEGEND, eligible = true))
        session.dismiss(OneTimeHintIds.MAIN_DESTINATION_LEGEND)

        assertFalse(session.shouldShow(OneTimeHintIds.MAIN_DESTINATION_LEGEND, eligible = true))
        assertTrue(session.shouldShow(OneTimeHintIds.MAIN_MEDIA_TYPE_LEGEND, eligible = true))
    }
}
