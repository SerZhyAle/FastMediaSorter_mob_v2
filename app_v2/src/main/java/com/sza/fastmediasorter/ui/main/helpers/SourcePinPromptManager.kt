package com.sza.fastmediasorter.ui.main.helpers

import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import com.sza.fastmediasorter.core.security.SourcePinSession
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.utils.collectOnLifecycle

/** Asks for the PIN a [SourcePinSession] is waiting for; leaving the dialog without it closes the screen. */
class SourcePinPromptManager(
    private val activity: ComponentActivity,
    private val session: SourcePinSession,
) {

    private val passwordManager by lazy { ResourcePasswordManager(activity, activity.layoutInflater) }
    private var isPrompting = false

    fun attach() {
        activity.collectOnLifecycle(session.awaitingPin) { resource ->
            // The flow replays its value on every return to the screen while the dialog is still up.
            if (resource != null && !isPrompting) prompt(resource)
        }
    }

    private fun prompt(resource: MediaResource) {
        isPrompting = true
        passwordManager.checkResourcePin(
            resource = resource,
            onDismissedWithoutPin = {
                isPrompting = false
                // A teardown dismisses the dialog too; finishing there would also end a recreated screen.
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) activity.finish()
            },
            onPasswordValidated = {
                isPrompting = false
                session.unlock()
            },
        )
    }
}
