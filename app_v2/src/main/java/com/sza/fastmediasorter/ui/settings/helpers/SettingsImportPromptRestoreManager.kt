package com.sza.fastmediasorter.ui.settings.helpers

import android.os.Bundle
import androidx.savedstate.SavedStateRegistry

/**
 * Carries the open "restore this backup?" prompt across a rotation: the screen is recreated and takes the
 * plain dialog with it, so the new screen reads the same backup again. Create it only after `onCreate`.
 */
internal class SettingsImportPromptRestoreManager(registry: SavedStateRegistry) {

    private var isOpen = false
    private var source: String? = null
    private var isReopenPending = false

    init {
        registry.consumeRestoredStateForKey(STATE_KEY)?.let { state ->
            isOpen = state.getBoolean(KEY_OPEN)
            source = state.getString(KEY_SOURCE)
            isReopenPending = isOpen
        }
        // A new view on the same fragment instance registers again.
        registry.unregisterSavedStateProvider(STATE_KEY)
        registry.registerSavedStateProvider(STATE_KEY) {
            Bundle().apply {
                putBoolean(KEY_OPEN, isOpen)
                putString(KEY_SOURCE, source)
            }
        }
    }

    /** [source] is the backup the prompt was built from; null stands for the automatic lookup. */
    fun opened(source: String?) {
        this.source = source
        isOpen = true
    }

    fun closed() {
        isOpen = false
    }

    /** Runs [reopen] once when a prompt was open as the previous screen was torn down. */
    fun restore(reopen: (String?) -> Unit) {
        if (isReopenPending) {
            isReopenPending = false
            reopen(source)
        }
    }

    private companion object {
        const val STATE_KEY = "settings_import_prompt"
        const val KEY_OPEN = "open"
        const val KEY_SOURCE = "source"
    }
}
