package com.sza.fastmediasorter.ui.streams

import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.Button
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.playback.resilience.StreamChannelOwnership
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureCode
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureDetail
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureReason
import com.sza.fastmediasorter.core.playback.resilience.StreamPlaybackSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * S5508, STREAM-BANK 2.17 item AM: Robolectric contract tests for [StreamUnavailableDialog] covering
 * conformance cases AM.1, AM.2, AM.3, AM.4, AM.6, and AM.7.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamUnavailableDialogContractTest {

    private lateinit var activity: AppCompatActivity

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_FastMediaSorter_App)
    }

    @Test
    fun `AM1 - full-screen catalog channel shows Retry, Copy report, Keep, Hide and never Delete`() {
        var kept = 0
        val dialog = showDialog(
            surface = StreamPlaybackSurface.FULL_SCREEN,
            ownership = StreamChannelOwnership.CATALOG,
            onKeep = { kept++ },
        )

        assertVisible(dialog, R.id.btnRetry, true)
        assertVisible(dialog, R.id.btnCopyReport, true)
        assertVisible(dialog, R.id.btnKeep, true)
        assertVisible(dialog, R.id.btnHide, true)
        assertVisible(dialog, R.id.btnDelete, false)

        dialog.findViewById<Button>(R.id.btnKeep)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertEquals(1, kept)
    }

    @Test
    fun `AM2 - inline-audio catalog channel shows Retry, Copy report, Keep, Hide and Back is Keep`() {
        var kept = 0
        val dialog = showDialog(
            surface = StreamPlaybackSurface.INLINE_AUDIO,
            ownership = StreamChannelOwnership.CATALOG,
            onKeep = { kept++ },
        )

        assertVisible(dialog, R.id.btnRetry, true)
        assertVisible(dialog, R.id.btnCopyReport, true)
        assertVisible(dialog, R.id.btnKeep, true)
        assertVisible(dialog, R.id.btnHide, true)
        assertVisible(dialog, R.id.btnDelete, false)

        dialog.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertEquals(1, kept)
    }

    @Test
    fun `AM3 - user-owned channel requires confirmation naming channel and dismissing keeps source`() {
        var deleted = 0
        val dialog = showDialog(
            channelTitle = "My Custom Radio",
            surface = StreamPlaybackSurface.INLINE_AUDIO,
            ownership = StreamChannelOwnership.USER_OWNED,
            onDeleteConfirmed = { deleted++ },
        )

        assertVisible(dialog, R.id.btnDelete, true)
        assertVisible(dialog, R.id.btnHide, false)

        dialog.findViewById<Button>(R.id.btnDelete)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val confirmDialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertNotNull(confirmDialog)
        val expectedMessage = activity.getString(R.string.streams_delete_confirm_message, "My Custom Radio")
        val messageView = confirmDialog.findViewById<android.widget.TextView>(android.R.id.message)
        assertEquals(expectedMessage, messageView?.text?.toString())

        // Dismissing confirmation keeps both the source and the failure dialog alive.
        confirmDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, deleted)
        assertTrue(dialog.isShowing)

        // Confirming deletes that source only.
        dialog.findViewById<Button>(R.id.btnDelete)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val secondConfirm = ShadowDialog.getLatestDialog() as AlertDialog
        secondConfirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, deleted)
        assertFalse(dialog.isShowing)
    }

    @Test
    fun `AM4 - unknown ownership shows Retry, Copy report, and Keep only`() {
        val dialog = showDialog(
            surface = StreamPlaybackSurface.FULL_SCREEN,
            ownership = StreamChannelOwnership.UNKNOWN,
        )

        assertVisible(dialog, R.id.btnRetry, true)
        assertVisible(dialog, R.id.btnCopyReport, true)
        assertVisible(dialog, R.id.btnKeep, true)
        assertVisible(dialog, R.id.btnHide, false)
        assertVisible(dialog, R.id.btnDelete, false)
    }

    @Test
    fun `AM6 - Copy report copies redacted allowlisted fields and keeps dialog open`() {
        var mutated = 0
        val dialog = StreamUnavailableDialog.show(
            activity = activity,
            request = StreamUnavailableDialog.Request(
                channelTitle = "Private User Channel",
                url = "https://bob:pass123@10.20.30.40:9000/stream?key=secretToken",
                surface = StreamPlaybackSurface.FULL_SCREEN,
                ownership = StreamChannelOwnership.CATALOG,
                offline = false,
                detail = StreamFailureDetail(StreamFailureReason.REFUSED, StreamFailureCode.HTTP_4XX),
                productVersion = "2.60.1",
                onRetry = { mutated++ },
                onHide = { mutated++ },
                onDeleteConfirmed = { mutated++ },
                onKeep = { mutated++ },
            ),
        )!!
        shadowOf(Looper.getMainLooper()).idle()

        dialog.findViewById<Button>(R.id.btnCopyReport)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Copy report must keep dialog open", dialog.isShowing)
        assertEquals(0, mutated)
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        assertTrue(copied.contains("surface: full-screen"))
        assertTrue(copied.contains("transport: https"))
        assertTrue(copied.contains("failure: http_4xx"))
        assertFalse(copied.contains("bob"))
        assertFalse(copied.contains("pass123"))
        assertFalse(copied.contains("10.20.30.40"))
        assertFalse(copied.contains("secretToken"))
        assertFalse(copied.contains("Private User Channel"))
    }

    @Test
    fun `Hide asks before hiding`() {
        val dialog = showDialog(
            surface = StreamPlaybackSurface.FULL_SCREEN,
            ownership = StreamChannelOwnership.CATALOG,
        )

        dialog.findViewById<Button>(R.id.btnHide)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("The failure dialog stays open under the confirmation", dialog.isShowing)
        assertTrue(ShadowDialog.getLatestDialog() !== dialog)
    }

    @Test
    fun `AM7 - Retry dismisses dialog and triggers retry without triggering Keep`() {
        var retried = 0
        var kept = 0
        val dialog = showDialog(
            surface = StreamPlaybackSurface.FULL_SCREEN,
            ownership = StreamChannelOwnership.CATALOG,
            onRetry = { retried++ },
            onKeep = { kept++ },
        )

        dialog.findViewById<Button>(R.id.btnRetry)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(dialog.isShowing)
        assertEquals(1, retried)
        assertEquals(0, kept)
    }

    @Test
    fun `broadcast refusal dialog shows full plain message with retry for viewer cap and close-only for untrusted`() {
        var retried = 0
        var dismissed = 0
        val capDialog = StreamUnavailableDialog.showBroadcastRefusal(
            activity = activity,
            messageRes = R.string.stream_broadcast_no_place_left,
            onRetry = { retried++ },
            onDismiss = { dismissed++ },
        )!!
        shadowOf(Looper.getMainLooper()).idle()

        val capMessage = capDialog.findViewById<android.widget.TextView>(android.R.id.message)?.text?.toString()
        assertEquals(activity.getString(R.string.stream_broadcast_no_place_left), capMessage)
        capDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, retried)
        assertEquals(0, dismissed)

        var trustDismissed = 0
        val trustDialog = StreamUnavailableDialog.showBroadcastRefusal(
            activity = activity,
            messageRes = R.string.stream_broadcast_untrusted,
            onDismiss = { trustDismissed++ },
        )!!
        shadowOf(Looper.getMainLooper()).idle()

        val trustMessage = trustDialog.findViewById<android.widget.TextView>(android.R.id.message)?.text?.toString()
        assertEquals(activity.getString(R.string.stream_broadcast_untrusted), trustMessage)
        trustDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, trustDismissed)
    }

    private fun showDialog(
        channelTitle: String = "Test Channel",
        url: String = "https://stream.example/0.m3u8",
        surface: StreamPlaybackSurface,
        ownership: StreamChannelOwnership,
        onRetry: () -> Unit = {},
        onDeleteConfirmed: () -> Unit = {},
        onKeep: () -> Unit = {},
    ): AlertDialog {
        val dialog = StreamUnavailableDialog.show(
            activity = activity,
            request = StreamUnavailableDialog.Request(
                channelTitle = channelTitle,
                url = url,
                surface = surface,
                ownership = ownership,
                offline = false,
                detail = StreamFailureDetail(
                    StreamFailureReason.UNREACHABLE,
                    StreamFailureCode.TIMEOUT,
                ),
                productVersion = "2.60.1",
                onRetry = onRetry,
                onHide = {},
                onDeleteConfirmed = onDeleteConfirmed,
                onKeep = onKeep,
            ),
        )!!
        shadowOf(Looper.getMainLooper()).idle()
        return dialog
    }

    private fun assertVisible(dialog: AlertDialog, viewId: Int, expectedVisible: Boolean) {
        val view = dialog.findViewById<View>(viewId)
        assertNotNull(view)
        assertEquals(if (expectedVisible) View.VISIBLE else View.GONE, view!!.visibility)
    }
}
