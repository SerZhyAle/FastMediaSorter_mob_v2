package com.sza.fastmediasorter.ui.diagnostics.helpers

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** S5133: every rung of the ladder and every fall to the next one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LogHandoffManagerTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val launched = mutableListOf<Intent>()
    private val request = LogHandoffRequest("subject", "body", Uri.parse("content://test/archive.zip"))

    private fun manager(mailApp: Boolean, shareTargets: Boolean, picker: Boolean = true) = LogHandoffManager(
        context = context,
        launch = { intent ->
            if (intent.selector != null && !mailApp) throw ActivityNotFoundException("no mail app")
            launched += intent
        },
        hasHandler = { intent ->
            if (intent.action == Intent.ACTION_CREATE_DOCUMENT) picker else shareTargets
        },
    )

    @Test
    fun `send to author opens the mail app with the selector when one exists`() {
        val outcome = manager(mailApp = true, shareTargets = true).sendToAuthor(request)

        assertEquals(LogHandoffOutcome.OPENED, outcome)
        assertEquals(1, launched.size)
        assertNotNull("rung 1 lost the mailto selector", launched.single().selector)
        assertEquals(Intent.ACTION_SEND, launched.single().action)
    }

    @Test
    fun `without a mail app send to author falls to the chooser`() {
        val outcome = manager(mailApp = false, shareTargets = true).sendToAuthor(request)

        assertEquals(LogHandoffOutcome.OPENED, outcome)
        assertEquals(Intent.ACTION_CHOOSER, launched.single().action)
    }

    @Test
    fun `without any target send to author asks for a save`() {
        val outcome = manager(mailApp = false, shareTargets = false).sendToAuthor(request)

        assertEquals(LogHandoffOutcome.NEEDS_SAVE, outcome)
        assertTrue("something was launched with no target", launched.isEmpty())
    }

    @Test
    fun `share starts at the chooser and drops the selector`() {
        val outcome = manager(mailApp = true, shareTargets = true).share(request)

        assertEquals(LogHandoffOutcome.OPENED, outcome)
        val chooser = launched.single()
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val inner = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNull("the shared intent kept the mail-only selector", inner?.selector)
    }

    @Test
    fun `share with no target asks for a save`() {
        assertEquals(LogHandoffOutcome.NEEDS_SAVE, manager(mailApp = true, shareTargets = false).share(request))
    }

    @Test
    fun `a text-only request is sent as plain text`() {
        manager(mailApp = true, shareTargets = true).sendToAuthor(request.copy(attachment = null))

        assertEquals("text/plain", launched.single().type)
    }

    @Test
    fun `the document picker probe reflects the device`() {
        assertTrue(manager(mailApp = true, shareTargets = true, picker = true).canSaveDocument())
        assertFalse(manager(mailApp = true, shareTargets = true, picker = false).canSaveDocument())
    }
}
