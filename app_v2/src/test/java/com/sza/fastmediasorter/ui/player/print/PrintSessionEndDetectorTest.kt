package com.sza.fastmediasorter.ui.player.print

import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrintSessionEndDetectorTest {

    private val detector = PrintSessionEndDetector()

    @Test
    fun `a focus gain delivered after the dialog paused the activity is not a return`() {
        launchDialogFromResumedActivity()

        assertFalse(detector.isReturn(hasFocus = true))
    }

    @Test
    fun `focus regained after resume is a return`() {
        launchDialogFromResumedActivity()
        detector.onResume()

        assertTrue(detector.isReturn(hasFocus = true))
        assertFalse(detector.isReturn(hasFocus = false))
    }

    @Test
    fun `a focus gain before anything covered the activity is not a return`() {
        detector.onResume()
        detector.onExternalUiLaunched()

        assertFalse(detector.isReturn(hasFocus = true))
    }

    @Test
    fun `a relaunch that resumes and pauses again is not a return`() {
        detector.restore(awaiting = true, covered = true)
        detector.onResume()
        detector.onPause()

        assertFalse(detector.isReturn(hasFocus = true))
    }

    @Test
    fun `the adapter reports the end of the session after the wrapped one is finished`() {
        val calls = mutableListOf<String>()
        val adapter = FinishSignalPrintAdapter(recordingAdapter(calls)) { calls.add(SIGNAL) }

        adapter.onFinish()

        assertEquals(listOf(DELEGATE, SIGNAL), calls)
    }

    private fun launchDialogFromResumedActivity() {
        detector.onResume()
        detector.onExternalUiLaunched()
        detector.onPause()
    }

    private fun recordingAdapter(calls: MutableList<String>): PrintDocumentAdapter =
        object : PrintDocumentAdapter() {
            override fun onLayout(
                oldAttributes: PrintAttributes?,
                newAttributes: PrintAttributes,
                cancellationSignal: CancellationSignal,
                callback: LayoutResultCallback,
                extras: Bundle?,
            ) = Unit

            override fun onWrite(
                pages: Array<out PageRange>,
                destination: ParcelFileDescriptor,
                cancellationSignal: CancellationSignal,
                callback: WriteResultCallback,
            ) = Unit

            override fun onFinish() {
                calls.add(DELEGATE)
            }
        }

    private companion object {
        const val DELEGATE = "delegate"
        const val SIGNAL = "signal"
    }
}
