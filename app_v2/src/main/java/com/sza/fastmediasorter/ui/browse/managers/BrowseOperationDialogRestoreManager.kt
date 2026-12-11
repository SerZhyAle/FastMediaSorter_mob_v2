package com.sza.fastmediasorter.ui.browse.managers

import android.app.Dialog
import android.os.Bundle
import androidx.savedstate.SavedStateRegistry
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaFile

/** What an open copy, move or delete dialog works on. */
internal data class BrowseOperationDialogDraft(
    val operation: FileOperationType,
    val paths: List<String>
)

/**
 * Carries an open browse copy, move or delete dialog across activity recreation (a theme switch, process
 * death): the platform brings the activity back but never its plain dialogs. Create it only after the
 * activity's `super.onCreate`.
 */
internal class BrowseOperationDialogRestoreManager(registry: SavedStateRegistry) {

    private var restored: BrowseOperationDialogDraft? = registry.consumeRestoredStateForKey(STATE_KEY)?.toDraft()
    private var openDraft: () -> BrowseOperationDialogDraft? = { null }

    init {
        // A restored draft still waiting for its files is saved again, or a second recreation would lose it.
        registry.registerSavedStateProvider(STATE_KEY) { toBundle(openDraft() ?: restored) }
    }

    /** The restored draft, handed out once and only when [listed] holds every one of its files. */
    fun takeRestorable(listed: List<MediaFile>): BrowseOperationDialogDraft? {
        val draft = restored ?: return null
        val listedPaths = listed.mapTo(HashSet()) { it.path }
        return draft.takeIf { listedPaths.containsAll(it.paths) }?.also { restored = null }
    }

    /** Called once [dialog] is on screen. It is saved only while it stays open, so a cancelled one never returns. */
    fun attach(dialog: Dialog, operation: FileOperationType, paths: Collection<String>) {
        val draft = BrowseOperationDialogDraft(operation, paths.toList())
        restored = null
        openDraft = { draft.takeIf { dialog.isShowing } }
    }

    private fun toBundle(draft: BrowseOperationDialogDraft?): Bundle {
        val bundle = Bundle()
        // Saved state crosses a binder transaction: a huge selection is dropped instead of crashing the app.
        if (draft != null && draft.paths.sumOf { it.length } <= MAX_SAVED_CHARS) {
            bundle.putString(KEY_OPERATION, draft.operation.name)
            bundle.putStringArrayList(KEY_PATHS, ArrayList(draft.paths))
        }
        return bundle
    }

    private fun Bundle.toDraft(): BrowseOperationDialogDraft? {
        val saved = getString(KEY_OPERATION)
        val operation = FileOperationType.entries.firstOrNull { it.name == saved } ?: return null
        val paths = getStringArrayList(KEY_PATHS).orEmpty()
        return BrowseOperationDialogDraft(operation, paths).takeIf { paths.isNotEmpty() }
    }

    private companion object {
        const val STATE_KEY = "browse_operation_dialog"
        const val KEY_OPERATION = "operation"
        const val KEY_PATHS = "paths"
        const val MAX_SAVED_CHARS = 100_000
    }
}
