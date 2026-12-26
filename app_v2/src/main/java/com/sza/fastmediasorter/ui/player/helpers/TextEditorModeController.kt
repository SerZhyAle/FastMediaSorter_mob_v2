package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.graphics.Rect
import android.text.TextWatcher
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.notes.ActiveNoteDraft
import com.sza.fastmediasorter.domain.notes.ActiveNoteDraftStore
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.common.showSoftInputImplicitly
import com.sza.fastmediasorter.ui.editor.actions.EditorActionPanel
import com.sza.fastmediasorter.ui.editor.dirty.EditorDirtyStateTracker
import com.sza.fastmediasorter.util.NotesFolderPolicy
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Enter / exit / save lifecycle for the text-editor in [TextViewerManager]. Extracted to keep the host class under the 1000-LOC budget. */
@Suppress("LongParameterList") // the host's editor state is passed as accessors, one per field it owns
internal class TextEditorModeController(
    private val context: Context,
    private val safeViews: PlayerBindingSafeViews,
    private val coroutineScope: CoroutineScope,
    private val settingsRepository: SettingsRepository,
    private val networkFileManager: NetworkFileManager,
    private val actionPanelManager: EditorActionPanel,
    private val findReplaceManager: TextEditorFindReplaceManager,
    private val checklistManager: TextEditorChecklistManager,
    private val dirtyTracker: EditorDirtyStateTracker<String>,
    private val editContentFlow: MutableStateFlow<String>,
    private val dirtyTextWatcher: TextWatcher,
    private val defaultTextFontSizeSp: Float,
    private val getCurrentFile: () -> MediaFile?,
    private val getOriginalTextWithoutNumbers: () -> String,
    private val setOriginalTextWithoutNumbers: (String) -> Unit,
    private val getTextFilePager: () -> TextFilePager?,
    private val getAutoSaveManager: () -> TextEditorAutoSaveManager?,
    private val setAutoSaveManager: (TextEditorAutoSaveManager?) -> Unit,
    private val getAutoFitFontManager: () -> TextEditorAutoFitFontManager?,
    private val setAutoFitFontManager: (TextEditorAutoFitFontManager?) -> Unit,
    private val getUndoRedoManager: () -> TextUndoRedoManager?,
    private val setUndoRedoManager: (TextUndoRedoManager?) -> Unit,
    private val applyLineNumbers: (String, Boolean, Int) -> String,
    private val onFileSaved: suspend (String) -> Unit,
    private val showError: (String) -> Unit,
    private val ioDispatcher: CoroutineDispatcher,
    // S0704: non-null only in the unified player; null in standalone (direct progressBar write).
    private val loadingIndicatorCoordinator: PlayerLoadingIndicatorCoordinator? = null,
    private val activeNoteDraftStore: ActiveNoteDraftStore? = null,
    private val isDeferredNote: (String) -> Boolean = { false },
    private val deferredNoteInfo: (String) -> Pair<String, String>? = { null },
) {

    // A property, not a constructor parameter: the host command panel lays itself out around the
    // editor state and the editor owns when that state changes, but the host wires this after construction.
    var onEditorVisibilityChanged: () -> Unit = {}

    // The editor opens after an off-main draft read; a repeated tap or exitEditMode must cancel the pending open.
    private var pendingEnterJob: Job? = null
    private var pendingFontScaleJob: Job? = null
    private var documentSaveJob: Job? = null
    private var activeDraftDebounceJob: Job? = null
    private var editorSession = 0
    private val documentSaveManager by lazy { TextDocumentSaveManager(context, ioDispatcher) }

    /** S0704: route the save spinner through the coordinator when present, else write directly. */
    private fun setTextSaveSpinner(visible: Boolean) {
        val coord = loadingIndicatorCoordinator
        if (coord != null) {
            if (visible) coord.show(LoadingSource.TEXT_SAVE) else coord.hide(LoadingSource.TEXT_SAVE)
        } else {
            safeViews.progressBarOrNull?.isVisible = visible
        }
    }

    fun enterEditMode(autoOpen: Boolean = false) {
        val pager = getTextFilePager()
        if (pager != null && !pager.isSinglePage()) {
            Toast.makeText(context, R.string.text_editing_large_file, Toast.LENGTH_SHORT).show()
            return
        }
        val originalText = getOriginalTextWithoutNumbers().ifBlank { safeViews.tvTextContent.text.toString() }
        val filePath = getCurrentFile()?.path ?: ""
        val existingManager = getAutoSaveManager()
        pendingEnterJob?.cancel()
        pendingEnterJob = coroutineScope.launch {
            // Resolving filesDir, reading the draft, and loading font-scale prefs are disk access.
            val loaded = withContext(ioDispatcher) {
                val resolved = existingManager ?: TextEditorAutoSaveManager(
                    tempDir = File(context.filesDir.parentFile, "temp"),
                    coroutineScope = coroutineScope,
                    ioDispatcher = ioDispatcher,
                )
                val activeDraft = activeNoteDraftStore?.read()?.takeIf { it.filePath == filePath }
                val rawFileDraft = resolved.restoreDraft(filePath)
                // An orphaned per-file draft older than the synced note file must never overwrite newer content.
                val orphanedStaleNoteDraft = activeNoteDraftStore != null &&
                    activeDraft == null &&
                    rawFileDraft != null &&
                    NotesFolderPolicy.isNotePath(filePath) &&
                    resolved.isDraftOlderThanSource(filePath)
                if (orphanedStaleNoteDraft) {
                    resolved.deleteDraft(filePath)
                }
                val fileDraft = if (orphanedStaleNoteDraft) null else rawFileDraft
                EditorOpenPayload(
                    manager = resolved,
                    fileDraft = fileDraft,
                    activeDraft = activeDraft,
                    rememberedFontSize = TextFontScalePrefs.get(context, filePath, ioDispatcher),
                )
            }
            if (getAutoSaveManager() == null) setAutoSaveManager(loaded.manager)
            // The user may have paged to another file while the draft was read.
            if (getCurrentFile()?.path.orEmpty() != filePath) return@launch
            showEditor(originalText, loaded.fileDraft, loaded.activeDraft, filePath, loaded.rememberedFontSize)
        }
    }

    private fun showEditor(
        originalText: String,
        draft: String?,
        activeDraft: ActiveNoteDraft?,
        filePath: String,
        rememberedFontSize: Float?,
    ) {
        editorSession++
        var textToEdit = originalText
        val restoredDraft = activeDraft?.content ?: draft
        if (restoredDraft != null && restoredDraft != textToEdit) {
            textToEdit = restoredDraft
            Toast.makeText(context, R.string.draft_restored, Toast.LENGTH_LONG).show()
        }
        safeViews.etTextContent.setText(textToEdit)
        showEditorViews()
        // Rebaseline against originalText (disk state) so a restored draft stays marked dirty and
        // Save & Close commits it instead of treating it as unchanged.
        editContentFlow.value = textToEdit
        dirtyTracker.rebaseline(originalText)
        attachEditorHelpers(filePath, rememberedFontSize)
        checklistManager.onEnterEditMode(textToEdit, forceChecklistMode = activeDraft?.isChecklistMode)
        if (!checklistManager.isChecklistMode && activeDraft != null) {
            safeViews.etTextContent.setSelection(
                activeDraft.selectionStart.coerceIn(0, textToEdit.length),
                activeDraft.selectionEnd.coerceIn(0, textToEdit.length),
            )
        }
    }

    /** Schedule debounced per-file and active-note draft persistence as the user types. */
    fun onEditorTextChanged(text: String) {
        if (!safeViews.textEditContainer.isVisible) return
        getAutoSaveManager()?.onTextChanged(text)
        val filePath = getCurrentFile()?.path.orEmpty()
        if (!NotesFolderPolicy.isNotePath(filePath)) return
        activeDraftDebounceJob?.cancel()
        activeDraftDebounceJob = coroutineScope.launch {
            delay(ACTIVE_DRAFT_DEBOUNCE_MS)
            persistActiveNoteDraftSnapshot(filePath, text)
        }
    }

    /**
     * Flush unsaved text immediately when the host pauses, receives Back, or tears down, so an
     * accidental exit never drops unsaved edits or orphans a deferred new note.
     */
    fun flushUnsavedDraft() {
        if (!safeViews.textEditContainer.isVisible) return
        activeDraftDebounceJob?.cancel()
        activeDraftDebounceJob = null
        val filePath = getCurrentFile()?.path.orEmpty()
        if (filePath.isBlank()) return
        val text = checklistManager.captureCurrentSerializedText()
            ?: safeViews.etTextContent.text?.toString().orEmpty()
        val deferred = isDeferredNote(filePath)
        val hasUnsavedChanges = if (deferred) text.isNotBlank() else text != getOriginalTextWithoutNumbers()
        if (hasUnsavedChanges) {
            getAutoSaveManager()?.flushNow(text)
        }
        if (NotesFolderPolicy.isNotePath(filePath)) {
            persistActiveNoteDraftSnapshot(filePath, text)
        }
    }

    /** Clear per-file and active-note drafts after a successful Save and re-arm auto-save if still editing. */
    fun onNoteSaved(oldPath: String, newPath: String, savedContent: String) {
        activeDraftDebounceJob?.cancel()
        activeDraftDebounceJob = null
        setOriginalTextWithoutNumbers(savedContent)
        activeNoteDraftStore?.clearAsync(oldPath)
        if (newPath != oldPath) {
            activeNoteDraftStore?.clearAsync(newPath)
        }
        getAutoSaveManager()?.let { autoSave ->
            autoSave.deleteDraftAsync(oldPath)
            if (newPath != oldPath) autoSave.deleteDraftAsync(newPath)
            if (safeViews.textEditContainer.isVisible && getCurrentFile()?.path == newPath) {
                autoSave.startAutoSave(safeViews.etTextContent, newPath)
            }
        }
    }

    /** Discard both per-file and active-note drafts when the user explicitly taps Cancel. */
    fun onEditorDiscarded() {
        activeDraftDebounceJob?.cancel()
        activeDraftDebounceJob = null
        val filePath = getCurrentFile()?.path.orEmpty()
        if (filePath.isBlank()) return
        activeNoteDraftStore?.clearAsync(filePath)
        getAutoSaveManager()?.deleteDraftAsync(filePath)
    }

    private fun persistActiveNoteDraftSnapshot(filePath: String, text: String) {
        val store = activeNoteDraftStore ?: return
        val deferred = isDeferredNote(filePath)
        val hasUnsavedChanges = if (deferred) text.isNotBlank() else text != getOriginalTextWithoutNumbers()
        if (!hasUnsavedChanges) {
            store.clearAsync(filePath)
            return
        }
        val deferredMeta = deferredNoteInfo(filePath)
        val file = File(filePath)
        val targetParentPath = deferredMeta?.first ?: file.parent.orEmpty()
        val intendedName = deferredMeta?.second ?: file.name
        store.saveAsync(
            ActiveNoteDraft(
                filePath = filePath,
                intendedName = intendedName,
                targetParentPath = targetParentPath,
                content = text,
                isDeferredNewNote = deferred,
                isChecklistMode = checklistManager.isChecklistMode,
                selectionStart = safeViews.etTextContent.selectionStart.coerceAtLeast(0),
                selectionEnd = safeViews.etTextContent.selectionEnd.coerceAtLeast(0),
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    /**
     * S4714: release every listener and helper bound to the current editor views before the host
     * discards them. Visibility, the dirty baseline and the draft file are left alone: the editor is
     * still open, only its views are being replaced.
     */
    fun detachFromViews() {
        pendingEnterJob?.cancel()
        pendingEnterJob = null
        pendingFontScaleJob?.cancel()
        pendingFontScaleJob = null
        releaseEditorHelpers()
    }

    private fun releaseEditorHelpers() {
        activeDraftDebounceJob?.cancel()
        activeDraftDebounceJob = null
        checklistManager.detachFromViews()
        unbindImeInsets()
        getUndoRedoManager()?.detach()
        setUndoRedoManager(null)
        getAutoSaveManager()?.stopAutoSave()
        // S0189 Phase 09: once the editor closes, later EditText changes must not dirty the tracker.
        safeViews.etTextContent.removeTextChangedListener(dirtyTextWatcher)
        findReplaceManager.detachCursorPositionTracking()
        // S0189 Phase 07: detach auto-fit font manager.
        getAutoFitFontManager()?.detach()
        setAutoFitFontManager(null)
    }

    /**
     * S4714: re-open the editor on a re-inflated tree with the buffer carried from the outgoing one.
     * Never reads the file or the draft - that would drop unsaved text - and never rebaselines the
     * dirty tracker, so text that was unsaved before the rotation stays marked unsaved.
     */
    fun reattachEditor(
        text: String,
        selectionStart: Int,
        selectionEnd: Int,
        isChecklistMode: Boolean = false,
    ) {
        safeViews.etTextContent.setText(text)
        showEditorViews()
        editContentFlow.value = text
        val filePath = getCurrentFile()?.path.orEmpty()
        val cachedFontSize = if (TextFontScalePrefs.isLoaded()) TextFontScalePrefs.getCached(filePath) else null
        attachEditorHelpers(filePath, cachedFontSize)
        checklistManager.onEnterEditMode(text, forceChecklistMode = isChecklistMode)
        if (!TextFontScalePrefs.isLoaded() && filePath.isNotBlank()) {
            pendingFontScaleJob?.cancel()
            pendingFontScaleJob = coroutineScope.launch {
                val remembered = TextFontScalePrefs.get(context, filePath, ioDispatcher)
                if (remembered != null && getCurrentFile()?.path == filePath) {
                    getAutoFitFontManager()?.lockToSize(remembered)
                }
            }
        }
        safeViews.etTextContent.setSelection(
            selectionStart.coerceIn(0, text.length),
            selectionEnd.coerceIn(0, text.length),
        )
    }

    private fun showEditorViews() {
        safeViews.textScrollView.isVisible = false
        safeViews.btnCopyTextCmd.isVisible = false
        safeViews.btnEditTextCmd.isVisible = false
        safeViews.btnTranslateTextCmd.isVisible = false
        safeViews.btnSearchTextCmd.isVisible = false
        safeViews.textEditContainer.isVisible = true
        // A note screen shows the text, save and delete: file-editing tools stay out of it.
        val isNote = NotesFolderPolicy.isNotePath(getCurrentFile()?.path.orEmpty())
        safeViews.btnEditorFind.isVisible = !isNote
        safeViews.btnEditorFindReplace.isVisible = !isNote
        if (isNote) safeViews.tvEditorCursorPos.text = ""
        bindImeInsets()
        safeViews.etTextContent.requestFocus()
        onEditorVisibilityChanged()
    }

    /**
     * Both hosts draw edge-to-edge, so the window is never resized for the keyboard: without this
     * padding the lower part of the editor stays behind it and cannot be scrolled to.
     */
    private fun bindImeInsets() {
        val container = safeViews.textEditContainer
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val keyboardBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            // The host already reserves the system-bar gap below the content area; the keyboard inset spans it too.
            val barsBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            // That gap is the host's only bottom reservation, so a cutout deeper than it is kept clear here (Rule 17).
            val cutoutBottom = insets.getInsets(WindowInsetsCompat.Type.displayCutout()).bottom
            val overlap = (maxOf(keyboardBottom, cutoutBottom) - barsBottom).coerceAtLeast(0)
            if (view.paddingBottom != overlap) {
                view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, overlap)
                if (overlap > 0) revealCursorLine()
            }
            insets
        }
        ViewCompat.requestApplyInsets(container)
    }

    private fun unbindImeInsets() {
        val container = safeViews.textEditContainer
        ViewCompat.setOnApplyWindowInsetsListener(container, null)
        container.setPadding(container.paddingLeft, container.paddingTop, container.paddingRight, 0)
    }

    /** The shrunk scroll area keeps its offset, so the caret line may land under the keyboard; scroll it back. */
    private fun revealCursorLine() {
        val editText = safeViews.etTextContent
        editText.post {
            val layout = editText.layout ?: return@post
            val line = layout.getLineForOffset(editText.selectionEnd.coerceAtLeast(0))
            val lineTop = layout.getLineTop(line) + editText.totalPaddingTop
            val lineBottom = layout.getLineBottom(line) + editText.totalPaddingTop
            editText.requestRectangleOnScreen(Rect(0, lineTop, editText.width, lineBottom))
        }
    }

    /** Wires everything an open editor needs onto the current views; the caller has already set the text. */
    private fun attachEditorHelpers(filePath: String, rememberedFontSize: Float?) {
        safeViews.etTextContent.removeTextChangedListener(dirtyTextWatcher)
        safeViews.etTextContent.addTextChangedListener(dirtyTextWatcher)
        actionPanelManager.onEnterEditMode()
        // S0189 Phase 07: auto-fit font - uses max of persistent setting; locks on manual swipe.
        // S0189 asked for the largest font on a note being created; an existing file opens at reader size.
        val maxFontSp = if (getOriginalTextWithoutNumbers().isBlank()) {
            defaultTextFontSizeSp * com.sza.fastmediasorter.domain.models.TranslationFontSize.HUGE.multiplier
        } else {
            defaultTextFontSizeSp
        }
        getAutoFitFontManager()?.detach()
        setAutoFitFontManager(
            TextEditorAutoFitFontManager(
                editText = safeViews.etTextContent,
                scrollView = safeViews.textEditScrollView,
                maxSizeSp = maxFontSp,
            ).also {
                it.attach()
                it.reset()
                rememberedFontSize?.let(it::lockToSize)
            }
        )
        getUndoRedoManager()?.detach() // M-10 fix.
        setUndoRedoManager(
            TextUndoRedoManager(safeViews.etTextContent) { canUndo, canRedo ->
                safeViews.btnUndo.alpha = if (canUndo) 1f else 0.3f
                safeViews.btnUndo.isEnabled = canUndo
                safeViews.btnRedo.alpha = if (canRedo) 1f else 0.3f
                safeViews.btnRedo.isEnabled = canRedo
            }.also { it.attach() }
        )
        getAutoSaveManager()?.startAutoSave(safeViews.etTextContent, filePath)
        findReplaceManager.setupCursorPositionTracking()
        if (!checklistManager.isChecklistMode) {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInputImplicitly(safeViews.etTextContent)
        }
    }

    fun exitEditMode() {
        editorSession++
        pendingEnterJob?.cancel()
        pendingEnterJob = null
        pendingFontScaleJob?.cancel()
        pendingFontScaleJob = null
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(safeViews.etTextContent.windowToken, 0)
        checklistManager.onExitEditMode()
        releaseEditorHelpers()
        actionPanelManager.onExitEditMode()
        findReplaceManager.closeFindPanel()
        safeViews.textEditContainer.isVisible = false
        safeViews.textScrollView.isVisible = true
        safeViews.btnCopyTextCmd.isVisible = true
        safeViews.btnEditTextCmd.isVisible = true
        safeViews.btnSearchTextCmd.isVisible = true
        onEditorVisibilityChanged()
    }

    fun saveContentDocument(canWrite: Boolean, allowCopy: Boolean, onSuccess: () -> Unit): Boolean {
        val source = getCurrentFile()?.takeIf { it.path.startsWith("content://") } ?: return false
        if (documentSaveJob?.isActive != true) {
            documentSaveJob = launchDocumentSave(source, canWrite, allowCopy, onSuccess)
        }
        return true
    }

    private fun launchDocumentSave(
        source: MediaFile,
        canWrite: Boolean,
        allowCopy: Boolean,
        onSuccess: () -> Unit,
    ): Job {
        checklistManager.commitPendingInlineEdit()
        val content = safeViews.etTextContent.text.toString()
        val pager = getTextFilePager()
        val canOverwrite = canWrite && source.attributes?.readOnly != true
        val session = editorSession
        val isCurrent = {
            editorSession == session && getCurrentFile() === source && safeViews.textEditContainer.isVisible
        }
        return coroutineScope.launch {
            val saved = documentSaveManager.save(source, content, pager, canOverwrite, allowCopy, isCurrent, showError)
            if (saved == null) return@launch
            if (!isCurrent()) return@launch
            if (saved == TextDocumentSaveManager.Destination.ORIGINAL) {
                applyDocumentSave(source, content, isCurrent)
            }
            if (!isCurrent()) return@launch
            Toast.makeText(context, R.string.toast_text_saved, Toast.LENGTH_SHORT).show()
            if (safeViews.etTextContent.text.toString() == content) onSuccess()
        }
    }

    private suspend fun applyDocumentSave(source: MediaFile, content: String, isCurrent: () -> Boolean) {
        val showLineNumbers = withContext(ioDispatcher) {
            settingsRepository.getSettings().first().showTextLineNumbers
        }
        if (!isCurrent()) return
        setOriginalTextWithoutNumbers(content)
        safeViews.tvTextContent.text = applyLineNumbers(content, showLineNumbers, 1)
        dirtyTracker.rebaseline(content)
        activeNoteDraftStore?.clearAsync(source.path)
        getAutoSaveManager()?.takeIf { safeViews.etTextContent.text.toString() == content }?.let { autoSave ->
            autoSave.stopAutoSave()
            autoSave.deleteDraft(source.path)
            if (isCurrent()) autoSave.startAutoSave(safeViews.etTextContent, source.path)
        }
        if (isCurrent()) onFileSaved(content)
    }

    fun saveEditedText(onSuccess: () -> Unit) {
        checklistManager.commitPendingInlineEdit()
        val newText = safeViews.etTextContent.text.toString()
        val fileToSave = getCurrentFile() ?: run {
            showError(context.getString(R.string.text_file_not_found))
            return
        }
        setTextSaveSpinner(true)
        coroutineScope.launch(ioDispatcher) {
            try {
                val localFile = networkFileManager.prepareFileForWrite(fileToSave)
                if (localFile == null) {
                    withContext(Dispatchers.Main) {
                        setTextSaveSpinner(false)
                        showError(context.getString(R.string.text_file_save_failed))
                    }
                    return@launch
                }
                localFile.writeText(newText)
                MediaStoreNotifier.notifyFile(context, localFile.absolutePath, "text-edit")
                val isNetworkFile = !fileToSave.path.startsWith("/")
                if (isNetworkFile) {
                    val uploadSuccess = networkFileManager.uploadEditedFile(fileToSave, localFile)
                    if (!uploadSuccess) {
                        withContext(Dispatchers.Main) {
                            setTextSaveSpinner(false)
                            showError(context.getString(R.string.text_file_upload_failed_after_local_save))
                        }
                        return@launch
                    }
                    networkFileManager.clearEditingCache()
                }
                withContext(Dispatchers.Main) {
                    setTextSaveSpinner(false)
                    if (getCurrentFile()?.path == fileToSave.path) onFileSaved(newText)
                }
                val settings = settingsRepository.getSettings().first() // C-3 fix: read settings on IO, not Main.
                withContext(Dispatchers.Main) {
                    if (getCurrentFile()?.path != fileToSave.path ||
                        safeViews.etTextContent.text.toString() != newText
                    ) {
                        return@withContext
                    }
                    setOriginalTextWithoutNumbers(newText)
                    safeViews.tvTextContent.text = applyLineNumbers(newText, settings.showTextLineNumbers, 1)
                    activeNoteDraftStore?.clearAsync(fileToSave.path)
                    getAutoSaveManager()?.stopAutoSaveAndDeleteDraft()
                    exitEditMode()
                    Toast.makeText(context, R.string.toast_text_saved, Toast.LENGTH_SHORT).show()
                    onSuccess()
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("Error saving text file")
                withContext(Dispatchers.Main) {
                    setTextSaveSpinner(false)
                    showError(context.getString(R.string.text_file_save_failed))
                }
            }
        }
    }

    private data class EditorOpenPayload(
        val manager: TextEditorAutoSaveManager,
        val fileDraft: String?,
        val activeDraft: ActiveNoteDraft?,
        val rememberedFontSize: Float?,
    )

    private companion object {
        const val ACTIVE_DRAFT_DEBOUNCE_MS = 1_000L
    }
}
