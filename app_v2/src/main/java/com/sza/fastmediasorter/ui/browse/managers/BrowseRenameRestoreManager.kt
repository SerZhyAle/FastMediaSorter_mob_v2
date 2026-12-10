package com.sza.fastmediasorter.ui.browse.managers

import android.app.Dialog
import android.os.Bundle
import androidx.savedstate.SavedStateRegistry
import com.sza.fastmediasorter.domain.model.MediaFile

/** What an open rename dialog holds: [names] are the typed names, one per entry of [paths]. */
internal data class BrowseRenameDraft(
    val paths: List<String>,
    val names: List<String>,
    val pattern: String = ""
)

/**
 * Carries an open browse rename dialog across process death: the platform brings the activity back but
 * never its plain dialogs. Create it only after the activity's `super.onCreate`.
 */
internal class BrowseRenameRestoreManager(registry: SavedStateRegistry) {

    private var restored: BrowseRenameDraft? = registry.consumeRestoredStateForKey(STATE_KEY)?.toDraft()
    private var openDraft: () -> BrowseRenameDraft? = { null }

    init {
        // A restored draft still waiting for its files is saved again, or a second kill would lose it.
        registry.registerSavedStateProvider(STATE_KEY) { toBundle(openDraft() ?: restored) }
    }

    /** The files of the restored draft once the reloaded list holds every one of them, otherwise null. */
    fun restorableTargets(listed: List<MediaFile>): List<MediaFile>? {
        val paths = restored?.paths ?: return null
        val wanted = paths.toHashSet()
        val found = listed.filter { it.path in wanted }.associateBy { it.path }
        return paths.mapNotNull(found::get).takeIf { it.size == paths.size }
    }

    /**
     * Every rename dialog calls this once it is on screen. [write] receives the restored text when this
     * dialog is the restored one. [read] is asked for the current text only while [dialog] stays open,
     * so a cancelled rename never comes back.
     */
    fun attach(dialog: Dialog?, read: () -> BrowseRenameDraft, write: (BrowseRenameDraft) -> Unit) {
        val paths = read().paths
        restored?.takeIf { it.paths == paths }?.let(write)
        restored = null
        openDraft = { if (dialog?.isShowing == true) read() else null }
    }

    private fun toBundle(draft: BrowseRenameDraft?): Bundle {
        val bundle = Bundle()
        // Saved state crosses a binder transaction: a huge selection is dropped instead of crashing the app.
        if (draft != null && (draft.paths + draft.names).sumOf { it.length } <= MAX_SAVED_CHARS) {
            bundle.putStringArrayList(KEY_PATHS, ArrayList(draft.paths))
            bundle.putStringArrayList(KEY_NAMES, ArrayList(draft.names))
            bundle.putString(KEY_PATTERN, draft.pattern)
        }
        return bundle
    }

    private fun Bundle.toDraft(): BrowseRenameDraft? {
        val paths = getStringArrayList(KEY_PATHS).orEmpty()
        val names = getStringArrayList(KEY_NAMES).orEmpty()
        return BrowseRenameDraft(paths, names, getString(KEY_PATTERN).orEmpty())
            .takeIf { paths.isNotEmpty() && paths.size == names.size }
    }

    private companion object {
        const val STATE_KEY = "browse_rename_draft"
        const val KEY_PATHS = "paths"
        const val KEY_NAMES = "names"
        const val KEY_PATTERN = "pattern"
        const val MAX_SAVED_CHARS = 100_000
    }
}
