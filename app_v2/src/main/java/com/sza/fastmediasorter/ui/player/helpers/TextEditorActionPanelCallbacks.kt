package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry
import com.sza.fastmediasorter.domain.usecase.SaveTextNoteUseCase
import com.sza.fastmediasorter.ui.editor.actions.EditorActionCallbacks
import java.io.File

/** The dirty check and the question it raises before unsaved edits are thrown away. */
internal class UnsavedEditsGate(
    val isDirty: () -> Boolean,
    val confirm: (onSave: () -> Unit, onDiscard: () -> Unit) -> Unit,
)

internal class FallbackEditorActions(
    val rebaselineDirtyTracker: (String) -> Unit,
    val unsaved: UnsavedEditsGate,
    val saveEditedText: (() -> Unit) -> Unit,
    val saveContentDocument: (() -> Unit) -> Boolean,
    val sendTo: (String) -> Unit,
    val finishActivity: () -> Unit,
    val beforeCaptureText: () -> Unit = {},
    val onDraftCommitted: (oldPath: String, outcome: SaveTextNoteUseCase.SaveOutcome, content: String) -> Unit =
        { _, _, _ -> },
    val onDraftDiscarded: (unsavedFileToDelete: File?) -> Unit = {},
)

/** Editor-panel callbacks for [TextViewerManager]. Extracted to keep the host class under the 1000-LOC budget. */
internal class TextEditorActionPanelCallbacks(
    private val safeViews: PlayerBindingSafeViews,
    private val getSaveFlow: () -> TextEditorSaveFlow?,
    private val getCurrentLocalFile: () -> File?,
    private val getTextNoteStagingRegistry: () -> LocalStagingRegistry?,
    private val saveDialogDefaultName: (File) -> String,
    private val cacheNewlySavedNote: (
        SaveTextNoteUseCase.SaveOutcome,
        String,
        LocalStagingRegistry.StagedEntry?,
    ) -> Unit,
    private val fallbackActions: FallbackEditorActions,
    private val openCalculator: (String) -> Unit,
    private val exitEditMode: () -> Unit,
) {
    fun build(): EditorActionCallbacks = EditorActionCallbacks(
        onSave = ::onSave,
        onSaveAndClose = ::onSaveAndClose,
        onSendTo = ::onSendTo,
        onOpenCalculator = ::onOpenCalculator,
        onCancel = ::onCancel,
    )

    private fun onSave() {
        fallbackActions.beforeCaptureText()
        if (fallbackActions.saveContentDocument {}) return
        val flow = getSaveFlow()
        val localFile = getCurrentLocalFile()
        val capturedContent = safeViews.etTextContent.text.toString()
        val stagedBeforeSave = stagedEntryOf(localFile)
        if (flow != null && localFile != null) {
            flow.commit(
                currentLocalFile = localFile,
                currentName = saveDialogDefaultName(localFile),
                askName = needsNameDialog(localFile),
                currentContent = capturedContent,
                afterSave = { outcome ->
                    cacheNewlySavedNote(outcome, capturedContent, stagedBeforeSave)
                    fallbackActions.onDraftCommitted(localFile.absolutePath, outcome, capturedContent)
                    // S0189: reset dirty-state - Save & Close on a clean buffer must skip the redundant re-save (orphans a file in staging dir otherwise).
                    fallbackActions.rebaselineDirtyTracker(capturedContent)
                },
            )
        } else {
            fallbackActions.saveEditedText { fallbackActions.rebaselineDirtyTracker(capturedContent) }
        }
    }

    private fun onSaveAndClose() {
        fallbackActions.beforeCaptureText()
        val flow = getSaveFlow()
        val localFile = getCurrentLocalFile()
        val capturedContent = safeViews.etTextContent.text.toString()
        // S0189: clean buffer (user did Save then Save&Close) - skip duplicate save and just return to Browse.
        if (!fallbackActions.unsaved.isDirty()) {
            fallbackActions.finishActivity()
            return
        }
        if (fallbackActions.saveContentDocument(fallbackActions.finishActivity)) return
        val stagedBeforeSave = stagedEntryOf(localFile)
        if (flow != null && localFile != null) {
            flow.commit(
                currentLocalFile = localFile,
                currentName = saveDialogDefaultName(localFile),
                askName = needsNameDialog(localFile),
                currentContent = capturedContent,
                afterSave = { outcome ->
                    cacheNewlySavedNote(outcome, capturedContent, stagedBeforeSave)
                    fallbackActions.onDraftCommitted(localFile.absolutePath, outcome, capturedContent)
                    fallbackActions.rebaselineDirtyTracker(capturedContent)
                    fallbackActions.finishActivity()
                },
            )
        } else {
            fallbackActions.saveEditedText {
                fallbackActions.rebaselineDirtyTracker(capturedContent)
                fallbackActions.finishActivity()
            }
        }
    }

    // S0459: unified outbound action. Save (in place / staged-rename) exactly as before, then open the
    // «Send to..» menu with the saved text; receivers (system Share, Keep-text, Email, ..) self-gate.
    private fun onSendTo() {
        fallbackActions.beforeCaptureText()
        val flow = getSaveFlow()
        val localFile = getCurrentLocalFile()
        val capturedContent = safeViews.etTextContent.text.toString()
        // A staged new note has no real name yet: it must still pass through the save dialog on a clean buffer.
        if (!fallbackActions.unsaved.isDirty() && !(localFile != null && isUnsavedNewNote(localFile))) {
            fallbackActions.sendTo(capturedContent)
            return
        }
        if (fallbackActions.saveContentDocument { fallbackActions.sendTo(capturedContent) }) return
        val stagedBeforeSave = stagedEntryOf(localFile)
        if (flow != null && localFile != null) {
            flow.commit(
                currentLocalFile = localFile,
                currentName = saveDialogDefaultName(localFile),
                askName = needsNameDialog(localFile),
                currentContent = capturedContent,
                afterSave = { outcome ->
                    cacheNewlySavedNote(outcome, capturedContent, stagedBeforeSave)
                    fallbackActions.onDraftCommitted(localFile.absolutePath, outcome, capturedContent)
                    fallbackActions.rebaselineDirtyTracker(capturedContent)
                    fallbackActions.sendTo(capturedContent)
                },
            )
        } else {
            fallbackActions.saveEditedText {
                fallbackActions.rebaselineDirtyTracker(capturedContent)
                fallbackActions.sendTo(capturedContent)
            }
        }
    }

    // A registered file that was never uploaded is a new note whose name was never chosen. A differing proposal
    // is a rename the user must see (checklist mode swaps the auto prefix). Any other file already has its name.
    private fun needsNameDialog(localFile: File): Boolean =
        isUnsavedNewNote(localFile) || saveDialogDefaultName(localFile) != localFile.name

    // An uploaded network note stays registered so it can be uploaded again, but it is no longer new.
    private fun isUnsavedNewNote(localFile: File): Boolean {
        val entry = getTextNoteStagingRegistry()?.lookup(localFile)
        return entry != null && entry.uploadedName == null
    }

    // Read before SaveTextNoteUseCase runs: a successful save unregisters or moves the entry, so the
    // post-save callback cannot tell a new note from an edited one.
    private fun stagedEntryOf(localFile: File?): LocalStagingRegistry.StagedEntry? =
        localFile?.let { getTextNoteStagingRegistry()?.lookup(it) }

    private fun onOpenCalculator() {
        val editable = safeViews.etTextContent.text
        val start = safeViews.etTextContent.selectionStart
        val end = safeViews.etTextContent.selectionEnd
        val selectedText = if (start >= 0 && end >= 0 && start != end) {
            val from = minOf(start, end).coerceIn(0, editable.length)
            val to = maxOf(start, end).coerceIn(0, editable.length)
            editable.substring(from, to)
        } else {
            ""
        }
        openCalculator(selectedText)
    }

    private fun onCancel() {
        // An open checklist row is not in the buffer yet, so the dirty check would miss it.
        fallbackActions.beforeCaptureText()
        if (fallbackActions.unsaved.isDirty()) {
            fallbackActions.unsaved.confirm(::onSaveAndClose, ::discardAndExit)
        } else {
            discardAndExit()
        }
    }

    private fun discardAndExit() {
        // S0189: deferred new-note that auto-save flushed to disk - delete the file and drop the registry entry so Cancel leaves no trace.
        // An uploaded note keeps its entry: the viewer stays on it and a later Save must still upload.
        val localFile = getCurrentLocalFile()
        val unsavedFileToDelete = if (localFile != null && isUnsavedNewNote(localFile)) {
            getTextNoteStagingRegistry()?.unregister(localFile)
            localFile
        } else {
            null
        }
        fallbackActions.onDraftDiscarded(unsavedFileToDelete)
        exitEditMode()
        // A discarded new note has no file behind it, so the read-only viewer would show a blank phantom.
        if (unsavedFileToDelete != null) fallbackActions.finishActivity()
    }
}
