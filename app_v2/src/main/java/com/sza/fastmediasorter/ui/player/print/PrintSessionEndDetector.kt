package com.sza.fastmediasorter.ui.player.print

/**
 * Tells when the user is back from the system UI that covers the print trampoline. Finishing while the
 * print dialog is still up destroys the activity that owns the document adapter and cancels the job.
 *
 * Focus, not resume, marks the return: relaunching a covered Activity runs resume-then-pause. A focus
 * gain alone is not enough either, because the one still queued from the launch can be delivered after
 * the dialog has already paused the Activity.
 */
internal class PrintSessionEndDetector {

    var awaitingExternalReturn = false
        private set
    var coveredByExternalUi = false
        private set
    private var resumed = false

    fun restore(awaiting: Boolean, covered: Boolean) {
        awaitingExternalReturn = awaiting
        coveredByExternalUi = covered
    }

    fun onExternalUiLaunched() {
        awaitingExternalReturn = true
    }

    fun onResume() {
        resumed = true
    }

    // The print dialog is translucent: it only pauses the Activity, onStop() never arrives.
    fun onPause() {
        resumed = false
        if (awaitingExternalReturn) {
            coveredByExternalUi = true
        }
    }

    fun isReturn(hasFocus: Boolean): Boolean = hasFocus && coveredByExternalUi && resumed
}
