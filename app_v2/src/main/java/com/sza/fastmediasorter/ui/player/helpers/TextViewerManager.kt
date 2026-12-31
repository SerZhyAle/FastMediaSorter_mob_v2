package com.sza.fastmediasorter.ui.player.helpers

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CapabilityAvailabilityAccessor
import com.sza.fastmediasorter.core.clipboard.copyTextToClipboard
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.text.BinaryContentDetector
import com.sza.fastmediasorter.domain.text.LineNumberedText
import com.sza.fastmediasorter.domain.text.TextSearchOptions
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.utils.CharsetDetector
import com.sza.fastmediasorter.utils.SyntaxHighlighter
import com.sza.fastmediasorter.utils.UserActionLogger
import io.noties.markwon.Markwon
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.nio.charset.Charset

/**
 * Manages text viewing/editing in PlayerActivity:
 * - Shows text viewer UI
 * - Loads text files (local/network/cloud via NetworkFileManager)
 * - Supports copy-to-clipboard and in-place edit/save (when resource is writable)
 * - Supports translation of text content via TranslationManager
 * - Supports dynamic font size adjustment via horizontal swipe gestures
 *
 * Find & Replace / editor toolbar: delegated to [TextEditorFindReplaceManager].
 * Translation overlay: delegated to [TextTranslationOverlayManager].
 */
@android.annotation.SuppressLint("SetTextI18n")
@Suppress("LongParameterList") // three hosts build it by name; the defaulted tail keeps them unchanged
class TextViewerManager(
    private val context: Context,
    private val root: View,
    private val networkFileManager: NetworkFileManager,
    private val settingsRepository: SettingsRepository,
    private val coroutineScope: CoroutineScope,
    private val callback: TextViewerCallback,
    private val translationManager: TranslationManager,
    // S0189 Phase 06: orchestrates save-with-rename dialog; null = fallback to legacy saveEditedText()
    private val saveFlow: TextEditorSaveFlow? = null,
    // S0189: registry of deferred new-note intents. Non-null in panel PlayerActivity,
    // null in StandalonePlayerActivity (which never creates notes).
    private val textNoteStagingRegistry: com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry? = null,
    // S0704: unified-player spinner owner. Non-null only in the unified PlayerActivity; null in the
    // standalone activities, where the bar keeps its single reactive driver and these helpers fall
    // back to direct progressBar writes.
    private val loadingIndicatorCoordinator: PlayerLoadingIndicatorCoordinator? = null,
    // The one IO seam of the viewer and its editor: a host holding the @IoDispatcher binding or a test passes its own.
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val activeNoteDraftStore: com.sza.fastmediasorter.domain.notes.ActiveNoteDraftStore? = null,
) {

    companion object {
        // Font size limits (in sp)
        private const val MIN_FONT_SIZE_SP = 6f
        private const val MAX_FONT_SIZE_SP = 72f
        private const val DEFAULT_TEXT_FONT_SIZE_SP = 14f
        private const val TABLET_DEFAULT_TEXT_FONT_SIZE_SP = 18f
        private const val TABLET_MIN_SW_DP = 600
        private const val DEFAULT_TRANSLATION_FONT_SIZE_SP = 14f

        // Swipe threshold as percentage of screen dimension
        private const val SWIPE_THRESHOLD_PERCENT = 0.05f // 5% of screen width/height
        private const val SWIPE_VELOCITY_THRESHOLD = 100
        private const val SYSTEM_READER_THEME = "SYSTEM"
    }

    interface TextViewerCallback {
        fun showError(message: String)
        fun showTranslationSettingsDialog()
        fun exitFullscreenMode()
        fun setTouchZonesEnabled(enabled: Boolean)
        fun showEncodingDialog()
        fun launchEditorCalculator(initialInput: String)
        fun launchSelectionCalculator(initialInput: String)

        // S0189: invoked by Save & Close to return the user to Browse with the new file.
        fun finishActivity()

        /**
         * The pinned «Select resource..» row of the editor's «Send to..» menu; null on a host that has
         * no copy dialog, so both send menus of the unified player offer the same rows.
         */
        fun sendToPickResource(): (() -> Unit)? = null

        /** The editor panel opened or closed; a host whose toolbar depends on that state re-lays it out. */
        fun onEditorVisibilityChanged() {}

        /** The editor overwrote [path] with [sizeBytes]; a host with a file list behind it updates the row. */
        fun onTextFileSaved(path: String, sizeBytes: Long) {}
    }

    private var currentFile: MediaFile? = null
    private var canWriteCurrentDocument = false
    private var currentLocalFile: java.io.File? = null

    // Paged reader
    private var textFilePager: TextFilePager? = null
    private var highlightJob: Job? = null
    private var currentCharset: Charset = Charsets.UTF_8
    private var fontScaleLoadJob: Job? = null

    // Markwon renderer (lazy init)
    private val markwon: Markwon by lazy { Markwon.create(context) }
    private var markdownRendered = true
    private var syntaxHighlightingEnabled = true

    // SYSTEM resolves to a concrete scheme, so only this flag tells the picker the preference is SYSTEM.
    private var followsSystemTheme = true

    // Reader theme - defaults to DARK on night-mode devices, LIGHT otherwise
    private var currentReaderTheme: TextReaderTheme = resolveTheme(SYSTEM_READER_THEME)

    // TTS
    private var ttsManager: TtsReadAloudManager? = null

    // Editor: undo/redo + auto-save
    private var undoRedoManager: TextUndoRedoManager? = null
    private var autoSaveManager: TextEditorAutoSaveManager? = null

    // Dynamic font sizes (session-scoped, persist until user exits player)
    private var textFontSizeSp: Float = defaultTextFontSizeSp()
    private var translationFontSizeSp: Float = DEFAULT_TRANSLATION_FONT_SIZE_SP

    private fun defaultTextFontSizeSp(): Float =
        if (context.resources.configuration.smallestScreenWidthDp >= TABLET_MIN_SW_DP) {
            TABLET_DEFAULT_TEXT_FONT_SIZE_SP
        } else {
            DEFAULT_TEXT_FONT_SIZE_SP
        }

    // Current font family (loaded from settings, applied to all text views)
    private var currentTypeface: android.graphics.Typeface = android.graphics.Typeface.SANS_SERIF

    // Store original text without line numbers for editing/translation
    private var originalTextWithoutNumbers: String = ""

    // Gesture detectors for font size adjustment
    private lateinit var textGestureDetector: GestureDetector
    private lateinit var translationGestureDetector: GestureDetector

    // S0189: when true, enterEditMode() is called automatically after text content loads
    private var autoOpenEditMode = false

    // S5468: a restored editor may open only on the file it was open on; null means whichever loads
    private var autoOpenEditPath: String? = null

    // S0189 Phase 09: action panel + dirty-state tracker built on the shared modules.
    // [editContentFlow] mirrors the EditText content; [dirtyTextWatcher] feeds it on every change.
    private val editContentFlow = kotlinx.coroutines.flow.MutableStateFlow("")
    private val dirtyTracker = com.sza.fastmediasorter.ui.editor.dirty.EditorDirtyStateTracker<String>(
        contentFlow = editContentFlow,
        initialBaseline = "",
    ).also { it.start(coroutineScope) }
    private val dirtyTextWatcher = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: android.text.Editable?) {
            val text = s?.toString().orEmpty()
            editContentFlow.value = text
            if (isEditorOpen()) editorModeController.onEditorTextChanged(text)
        }
    }
    private val calculatorEnabledFlow = MutableStateFlow(false)
    private val editorControlsJob = Job(coroutineScope.coroutineContext[Job])
    private val editorControlsScope = CoroutineScope(coroutineScope.coroutineContext + editorControlsJob)
    private var showHostCommandPanel = false

    // S0189 Phase 07: auto-fit font manager; created fresh on each enterEditMode
    private var autoFitFontManager: TextEditorAutoFitFontManager? = null
    private val safeViews = PlayerBindingSafeViews(root)
    private val contentNotices = TextContentNoticeManager(context, safeViews)
    private val rebindStateManager = TextViewerRebindStateManager()
    private var pendingRebindSnapshot: TextViewerRebindStateManager.Snapshot? = null

    // S1549: not a `by lazy` - it binds concrete editor-toolbar views, and a lazy would keep handing
    // out the discarded ones after a re-inflate, leaving Save/Cancel dead in the new layout.
    private var _actionPanelManager: com.sza.fastmediasorter.ui.editor.actions.EditorActionPanel? = null
    private val actionPanelManager: com.sza.fastmediasorter.ui.editor.actions.EditorActionPanel
        get() = _actionPanelManager ?: buildActionPanelManager().also { _actionPanelManager = it }

    // S4714: the editor controller is built once, but a re-inflate rebuilds the panel against the new
    // toolbar; this forwarder lets the controller always reach the panel of the current tree.
    private val currentActionPanel = object : com.sza.fastmediasorter.ui.editor.actions.EditorActionPanel {
        override fun setup(callbacks: com.sza.fastmediasorter.ui.editor.actions.EditorActionCallbacks) =
            actionPanelManager.setup(callbacks)
        override fun onEnterEditMode() {
            // Resetting the freshly bound toolbar would erase the tint already rendered for a dirty buffer.
            if (!dirtyTracker.isDirty.value) actionPanelManager.onEnterEditMode()
        }
        override fun onExitEditMode() = actionPanelManager.onExitEditMode()
        override fun addOverflowItems(menu: android.view.Menu) = actionPanelManager.addOverflowItems(menu)
    }

    private fun buildActionPanelManager(): com.sza.fastmediasorter.ui.editor.actions.EditorActionPanel {
        return com.sza.fastmediasorter.ui.editor.actions.EditorActionPanelBinder(
            buttons = com.sza.fastmediasorter.ui.editor.actions.EditorActionButtons(
                save = safeViews.btnEditorSave,
                saveClose = safeViews.btnEditorSaveClose,
                saveSend = safeViews.btnEditorSaveSend,
                sendKeep = safeViews.btnEditorSendKeep,
                more = safeViews.btnEditorMore,
                cancel = safeViews.btnEditorCancel,
            ),
            // S0189: dirty-state tint applies to the top editor toolbar (action buttons live there now).
            hostView = safeViews.editorToolbar,
            calculatorEnabled = calculatorEnabledFlow,
            isNote = ::isCurrentNote,
            isDirty = dirtyTracker.isDirty,
            coroutineScope = editorControlsScope,
            cleanColor = com.sza.fastmediasorter.ui.editor.dirty.DirtyToolbarTinter.TRANSPARENT_PRESERVE_ORIGINAL,
            dirtyColor = android.graphics.Color.parseColor("#992C2C"),
        )
    }

    /**
     * S1549: re-point at a re-inflated hierarchy. The loaded text, the current page and the editor
     * buffer stay in this instance; every delegate reads through the shared [safeViews], so
     * re-pointing that one object covers them all. The caller re-renders the current page after.
     *
     * S4714: the viewer and editor visibility and the editor buffer are read here, from the
     * outgoing tree, because both hosts call this after `setContentView` and before anything reads
     * the new tree; [rerenderAfterRebind] puts them back. A Calculator result inserted before the
     * re-inflate travels with the buffer, one inserted after it lands in the restored editor.
     */
    fun rebindLayoutRoot(newRoot: View) {
        val snapshot = rebindStateManager.capture(safeViews, checklistManager.isChecklistMode)
        pendingRebindSnapshot = snapshot
        if (snapshot.editorText != null) editorModeController.detachFromViews()
        editorControlsJob.cancelChildren()
        safeViews.rebindRoot(newRoot)
        _actionPanelManager = null
    }

    // Delegated helpers
    private val findReplaceManager: TextEditorFindReplaceManager = TextEditorFindReplaceManager(
        context = context,
        safeViews = safeViews,
        undoRedoProvider = { undoRedoManager },
        isCursorPositionSuppressed = { checklistManager.isChecklistMode || isCurrentNote() },
    )
    private val checklistManager: TextEditorChecklistManager = TextEditorChecklistManager(
        context = context,
        safeViews = safeViews,
        closeFindPanel = { findReplaceManager.closeFindPanel() },
        refreshTextCursorPos = { findReplaceManager.updateCursorPosition() },
    )

    private val translationOverlayManager = TextTranslationOverlayManager(
        context = context,
        safeViews = safeViews,
        settingsRepository = settingsRepository,
        coroutineScope = coroutineScope,
        translationManager = translationManager,
        getTranslationFontSizeSp = { translationFontSizeSp },
        applyTranslationFontSize = ::applyTranslationFontSize,
        callback = object : TextTranslationOverlayManager.TranslationCallback {
            override fun showError(message: String) = callback.showError(message)
            override fun showTranslationSettingsDialog() =
                callback.showTranslationSettingsDialog()
            override fun onTranslationToggled(enabled: Boolean) =
                updateTranslateButtonTint(enabled)
        }
    )
    private val ocrDisplayManager = TextOcrDisplayManager(
        safeViews = safeViews,
        getTextFontSizeSp = { textFontSizeSp },
        getTypeface = { currentTypeface },
        getTextGestureDetector = { textGestureDetector },
        resetTranslationState = { translationOverlayManager.resetState() },
        setTouchZonesEnabled = callback::setTouchZonesEnabled,
        loadingIndicatorCoordinator = loadingIndicatorCoordinator,
    )
    private val searchManager = TextViewerSearchManager(
        safeViews = safeViews,
        ioDispatcher = ioDispatcher,
        host = object : TextViewerSearchManager.Host {
            override fun pager() = textFilePager
            override fun rendersMarkdown() = isMarkdownRenderingOn()
            override suspend fun showPage(pager: TextFilePager, page: Int) {
                // Read-aloud speaks the page that is about to leave the screen.
                if (page != pager.currentPage) ttsManager?.stop()
                this@TextViewerManager.showPage(pager, page)
            }
            override fun rerenderPage() = reloadCurrentPage()
        },
    )

    fun setupControls() {
        // Setup gesture detectors for font size adjustment
        setupGestureDetectors()

        editorControlsJob.cancelChildren()
        editorControlsScope.launch {
            settingsRepository.getSettings()
                .map { it.enableCalculator }
                .distinctUntilChanged()
                .collect { enabled ->
                    calculatorEnabledFlow.value = enabled
                }
        }

        // Page navigation buttons
        safeViews.btnTextPagePrev.setOnClickListener {
            UserActionLogger.logButtonClick("TextPagePrev", "TextViewerManager")
            previousPage()
        }
        safeViews.btnTextPageNext.setOnClickListener {
            UserActionLogger.logButtonClick("TextPageNext", "TextViewerManager")
            nextPage()
        }
        // Long-press encoding indicator to re-open with different encoding
        safeViews.tvTextEncodingIndicator.setOnClickListener {
            callback.showEncodingDialog()
        }

        // Close button for text viewer (OCR result or text file)
        safeViews.btnCloseTextViewer.setOnClickListener {
            UserActionLogger.logButtonClick("CloseTextViewer", "TextViewerManager")
            if (currentFile == null) {
                // OCR result - just hide and restore image/video view
                hideOcrText()
            } else {
                // Text file - hide and exit fullscreen
                ttsManager?.stop()
                closePager()
                safeViews.textViewerContainer.isVisible = false
                safeViews.textScrollView.isVisible = false
                safeViews.textPageNavigation.isVisible = false
                safeViews.tvTextContent.text = ""
                currentFile = null
                callback.exitFullscreenMode()
            }
        }

        // Close button for translation overlay
        safeViews.btnCloseTranslation.setOnClickListener {
            UserActionLogger.logButtonClick("CloseTranslation", "TextViewerManager")
            translationOverlayManager.hideOverlay()
        }

        // Click on background to close translation overlay
        safeViews.translationOverlayBackground.setOnClickListener {
            translationOverlayManager.hideOverlay()
        }

        // Setup translation overlay click to expand/collapse + swipe for font size
        safeViews.translationOverlay.setOnClickListener {
            translationOverlayManager.toggleOverlaySize()
        }

        // Setup translation overlay touch listener for horizontal swipe gestures
        safeViews.translationScrollView.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) v.performClick()
            val handled = translationGestureDetector.onTouchEvent(event)
            // Let ScrollView handle vertical scrolling if gesture wasn't a horizontal swipe
            if (!handled) {
                v.onTouchEvent(event)
            }
            true
        }

        // Setup text viewer touch listener for horizontal swipe gestures
        safeViews.textScrollView.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) v.performClick()
            textGestureDetector.onTouchEvent(event)
            false // Let ScrollView handle scrolling
        }

        // Edit mode uses a different surface than the read-only viewer, so gestures must be
        // attached to the EditText itself or horizontal swipes never reach textGestureDetector.
        safeViews.etTextContent.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) v.performClick()
            textGestureDetector.onTouchEvent(event)
            false // Keep native EditText selection/scroll behaviour intact.
        }

        // Text action buttons (now in top command panel)
        safeViews.btnCopyTextCmd.setOnClickListener { copyShownText() }

        safeViews.btnEditTextCmd.setOnClickListener {
            enterEditMode()
        }

        // S0189: editor action panel callbacks - extracted to TextEditorActionPanelCallbacks.
        actionPanelManager.setup(
            TextEditorActionPanelCallbacks(
                safeViews = safeViews,
                getSaveFlow = ::saveFlowForOpenFile,
                getCurrentLocalFile = { currentLocalFile },
                getTextNoteStagingRegistry = { textNoteStagingRegistry },
                saveDialogDefaultName = ::saveDialogDefaultName,
                cacheNewlySavedNote = ::cacheNewlySavedNote,
                fallbackActions = FallbackEditorActions(
                    rebaselineDirtyTracker = dirtyTracker::rebaseline,
                    unsaved = UnsavedEditsGate({ dirtyTracker.isDirty.value }, ::confirmUnsavedEditorText),
                    saveEditedText = { onSuccess -> saveEditedText(onSuccess) },
                    saveContentDocument = { onSuccess ->
                        editorModeController.saveContentDocument(canWriteCurrentDocument, allowCopy = true, onSuccess)
                    },
                    sendTo = ::openSendToMenuForText,
                    finishActivity = callback::finishActivity,
                    beforeCaptureText = checklistManager::commitPendingInlineEdit,
                    onDraftCommitted = ::handleNoteCommitted,
                    onDraftDiscarded = { unsavedFile ->
                        if (unsavedFile != null) {
                            coroutineScope.launch(ioDispatcher + NonCancellable) {
                                if (unsavedFile.exists()) unsavedFile.delete()
                            }
                        }
                        editorModeController.onEditorDiscarded()
                    },
                ),
                openCalculator = callback::launchEditorCalculator,
                exitEditMode = ::exitEditMode,
            ).build()
        )

        // Editor toolbar buttons - delegated
        findReplaceManager.setupEditorToolbar()
        checklistManager.setupControls()
        checklistManager.applyTextAppearance(textFontSizeSp, currentTypeface)

        safeViews.btnTranslateTextCmd.setOnClickListener {
            if (!contentNotices.refuseAction()) {
                translationOverlayManager.toggleTranslation { originalTextForTranslation() }
            }
        }
        safeViews.btnTranslateTextCmd.setOnLongClickListener {
            callback.showTranslationSettingsDialog()
            true
        }

        // Click outside OCR text to dismiss (tap on container background, not on text itself)
        safeViews.textViewerContainer.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                v.performClick()
                // Only dismiss if showing OCR text (currentFile is null for OCR)
                if (currentFile == null && safeViews.textViewerContainer.isVisible) {
                    val textViewLocation = IntArray(2)
                    safeViews.tvTextContent.getLocationOnScreen(textViewLocation)
                    val textViewRect = android.graphics.Rect(
                        textViewLocation[0],
                        textViewLocation[1],
                        textViewLocation[0] + safeViews.tvTextContent.width,
                        textViewLocation[1] + safeViews.tvTextContent.height
                    )

                    val containerLocation = IntArray(2)
                    safeViews.textViewerContainer.getLocationOnScreen(containerLocation)
                    val touchX = containerLocation[0] + event.x.toInt()
                    val touchY = containerLocation[1] + event.y.toInt()

                    if (!textViewRect.contains(touchX, touchY)) {
                        hideOcrText()
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }

        // Extend the native selection ActionMode with "Translate" and "Search in Google"
        safeViews.tvTextContent.customSelectionActionModeCallback =
            DocumentSelectionActionModeCallback(
                showTranslate = CapabilityAvailabilityAccessor.isTranslationAvailable(context),
                getSelectedText = {
                    val start = safeViews.tvTextContent.selectionStart.coerceAtLeast(0)
                    val end = safeViews.tvTextContent.selectionEnd.coerceAtLeast(0)
                    safeViews.tvTextContent.text
                        ?.substring(minOf(start, end), maxOf(start, end)) ?: ""
                },
                onTranslate = { translationOverlayManager.translateSelectedText(it) },
                onSearchGoogle = { openGoogleSearch(context, it) },
                isCalculatorAvailable = { calculatorEnabledFlow.value },
                onOpenCalculator = callback::launchSelectionCalculator,
            )

        // Editor (EditText) selection: append "Calculator" to the platform selection menu.
        // Reuses the editor calculator round-trip so the result is inserted after the selection.
        safeViews.etTextContent.customSelectionActionModeCallback =
            EditorSelectionActionModeCallback(
                isCalculatorAvailable = { calculatorEnabledFlow.value },
                getSelectedText = {
                    val editable = safeViews.etTextContent.text
                    val start = safeViews.etTextContent.selectionStart.coerceAtLeast(0)
                    val end = safeViews.etTextContent.selectionEnd.coerceAtLeast(0)
                    editable?.substring(minOf(start, end), maxOf(start, end)) ?: ""
                },
                onOpenCalculator = callback::launchEditorCalculator,
            )
    }

    /** Setup gesture detectors for horizontal swipe to change font size + vertical swipe for page nav. Delegated to [TextViewerGestureDetectors]. */
    private fun setupGestureDetectors() {
        textGestureDetector = TextViewerGestureDetectors.buildTextDetector(
            context = context,
            root = root,
            safeViews = safeViews,
            getCurrentFile = { currentFile },
            getTextFilePager = { textFilePager },
            onIncreaseTextFontSize = ::increaseTextFontSize,
            onDecreaseTextFontSize = ::decreaseTextFontSize,
            onHideOcrText = ::hideOcrText,
            onNextPage = ::nextPage,
            onPreviousPage = ::previousPage,
            onExitFullscreenMode = callback::exitFullscreenMode,
        )
        translationGestureDetector = TextViewerGestureDetectors.buildTranslationDetector(
            context = context,
            root = root,
            onIncreaseTranslationFontSize = ::increaseTranslationFontSize,
            onDecreaseTranslationFontSize = ::decreaseTranslationFontSize,
            onToggleOverlaySize = translationOverlayManager::toggleOverlaySize,
        )
    }

    /** Apply font settings from session configuration. Called when user changes font settings in translation settings dialog. */
    fun applyFontSettings(settings: com.sza.fastmediasorter.domain.models.TranslationSessionSettings) {
        val baseTextSize = defaultTextFontSizeSp()
        val baseTranslationSize = DEFAULT_TRANSLATION_FONT_SIZE_SP

        if (settings.fontSize != com.sza.fastmediasorter.domain.models.TranslationFontSize.AUTO) {
            textFontSizeSp = (baseTextSize * settings.fontSize.multiplier)
                .coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
            translationFontSizeSp = (baseTranslationSize * settings.fontSize.multiplier)
                .coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
            applyTextFontSize()
            applyTranslationFontSize()
        } else {
            // AUTO mode - reset to defaults
            textFontSizeSp = baseTextSize
            translationFontSizeSp = baseTranslationSize
            applyTextFontSize()
            applyTranslationFontSize()
        }

        // Apply font family and save to class variable for later use (e.g., displayOcrText)
        currentTypeface = when (settings.fontFamily) {
            com.sza.fastmediasorter.domain.models.TranslationFontFamily.SERIF ->
                android.graphics.Typeface.SERIF
            com.sza.fastmediasorter.domain.models.TranslationFontFamily.MONOSPACE ->
                android.graphics.Typeface.MONOSPACE
            else -> android.graphics.Typeface.SANS_SERIF
        }
        safeViews.tvTextContent.typeface = currentTypeface
        safeViews.tvTranslatedText.typeface = currentTypeface
        checklistManager.applyTextAppearance(textFontSizeSp, currentTypeface)
    }

    private fun increaseTextFontSize() {
        val baseSizeSp = if (safeViews.textEditContainer.isVisible) {
            autoFitFontManager?.currentFontSizeSp() ?: textFontSizeSp
        } else {
            textFontSizeSp
        }
        textFontSizeSp = FontResizeController.increase(baseSizeSp, MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
        persistTextFontScale(currentFile?.path.orEmpty(), textFontSizeSp)
        applyTextFontSize()
        // S0189 Phase 07: manual swipe overrides auto-fit until next edit-mode open
        autoFitFontManager?.notifyManualOverride(textFontSizeSp)
        logFontResizeGesture(textFontSizeSp)
    }

    private fun decreaseTextFontSize() {
        val baseSizeSp = if (safeViews.textEditContainer.isVisible) {
            autoFitFontManager?.currentFontSizeSp() ?: textFontSizeSp
        } else {
            textFontSizeSp
        }
        textFontSizeSp = FontResizeController.decrease(baseSizeSp, MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
        persistTextFontScale(currentFile?.path.orEmpty(), textFontSizeSp)
        applyTextFontSize()
        // S0189 Phase 07: manual swipe overrides auto-fit until next edit-mode open
        autoFitFontManager?.notifyManualOverride(textFontSizeSp)
        logFontResizeGesture(textFontSizeSp)
    }

    /**
     * Overflow-menu twin of the rightward swipe. Resizes the translation overlay while it is shown,
     * because the overlay's own swipe does and the user is looking at that layer, not at the text under it.
     */
    fun zoomTextIn() {
        if (safeViews.translationOverlay.isVisible) increaseTranslationFontSize() else increaseTextFontSize()
    }

    /** Overflow-menu twin of the leftward swipe; picks the layer exactly as [zoomTextIn] does. */
    fun zoomTextOut() {
        if (safeViews.translationOverlay.isVisible) decreaseTranslationFontSize() else decreaseTextFontSize()
    }

    private fun persistTextFontScale(path: String, sizeSp: Float) {
        fontScaleLoadJob?.cancel()
        if (path.isBlank()) return
        TextFontScalePrefs.setInMemory(path, sizeSp)
        coroutineScope.launch { TextFontScalePrefs.set(context, path, sizeSp, ioDispatcher) }
    }

    private fun applyTextFontSize() {
        safeViews.tvTextContent.setTextSize(TypedValue.COMPLEX_UNIT_SP, textFontSizeSp)
        safeViews.etTextContent.setTextSize(TypedValue.COMPLEX_UNIT_SP, textFontSizeSp)
        checklistManager.applyTextAppearance(textFontSizeSp, currentTypeface)
    }

    private fun increaseTranslationFontSize() {
        translationFontSizeSp =
            FontResizeController.increase(translationFontSizeSp, MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
        applyTranslationFontSize()
        logFontResizeGesture(translationFontSizeSp)
    }

    private fun decreaseTranslationFontSize() {
        translationFontSizeSp =
            FontResizeController.decrease(translationFontSizeSp, MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
        applyTranslationFontSize()
        logFontResizeGesture(translationFontSizeSp)
    }

    private fun applyTranslationFontSize() {
        safeViews.tvTranslatedText.setTextSize(TypedValue.COMPLEX_UNIT_SP, translationFontSizeSp)
    }

    /** Apply translation font size (called from PlayerActivity for image translation). Uses the same font size setting as text translation to keep consistency. */
    fun applyTranslationFontSizeForImageTranslation() {
        applyTranslationFontSize()
    }

    // S0760: the per-step size Toast was removed (it arrived too late to help); the proportional
    // step is large enough to be self-evident. Gesture analytics are kept.
    private fun logFontResizeGesture(sizeSp: Float) {
        UserActionLogger.logGesture("FontSizeChange", "TextViewerManager", "size=${sizeSp.toInt()}sp")
    }

    private val viewerLoader by lazy {
        TextViewerLoader(
            context = context,
            safeViews = safeViews,
            coroutineScope = coroutineScope,
            settingsRepository = settingsRepository,
            networkFileManager = networkFileManager,
            textNoteStagingRegistry = textNoteStagingRegistry,
            applyTextFontSize = ::applyTextFontSize,
            closePager = ::closePager,
            showError = callback::showError,
            setCurrentLocalFile = { currentLocalFile = it },
            setOriginalTextWithoutNumbers = { originalTextWithoutNumbers = it },
            setMarkdownRendered = { markdownRendered = it },
            setSyntaxHighlightingEnabled = { syntaxHighlightingEnabled = it },
            setCurrentReaderTheme = { currentReaderTheme = it },
            setCurrentCharset = { currentCharset = it },
            setTextFilePager = { textFilePager = it },
            resolveTheme = ::resolveStoredTheme,
            renderPageContent = ::renderPageContent,
            updatePageIndicator = ::updatePageIndicator,
            isAutoOpenEditMode = {
                autoOpenEditMode && (autoOpenEditPath == null || autoOpenEditPath == currentFile?.path)
            },
            clearAutoOpenEditMode = {
                autoOpenEditMode = false
                autoOpenEditPath = null
            },
            enterEditMode = { autoOpen -> enterEditMode(autoOpen) },
            loadingIndicatorCoordinator = loadingIndicatorCoordinator,
            onTextCopyClicked = ::copyShownText,
            contentNotices = contentNotices,
        )
    }

    private fun copyShownText() {
        if (contentNotices.refuseAction()) return
        val text = safeViews.tvTextContent.text.toString()
        if (text.isNotEmpty()) {
            context.copyTextToClipboard("text", text)
        }
    }

    fun displayText(mediaFile: MediaFile, isWritable: Boolean) {
        // Stop in-flight read-aloud before swapping the source (TTS reads originalTextWithoutNumbers).
        ttsManager?.stop()
        forgetUploadedNote()
        currentFile = mediaFile
        canWriteCurrentDocument = isWritable
        // A file never resized keeps the session size, so paging between files behaves as before.
        fontScaleLoadJob?.cancel()
        if (TextFontScalePrefs.isLoaded()) {
            TextFontScalePrefs.getCached(mediaFile.path)?.let { remembered ->
                textFontSizeSp = remembered.coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
            }
        } else {
            fontScaleLoadJob = coroutineScope.launch {
                val remembered = TextFontScalePrefs.get(context, mediaFile.path, ioDispatcher)
                if (remembered != null && currentFile?.path == mediaFile.path) {
                    textFontSizeSp = remembered.coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
                    applyTextFontSize()
                    autoFitFontManager?.lockToSize(textFontSizeSp)
                }
            }
        }
        applyTextFontSize()
        viewerLoader.load(mediaFile, isWritable)
    }

    fun insertCalculatorResult(result: String) {
        if (result.isBlank() || !calculatorEnabledFlow.value) return
        val editable = safeViews.etTextContent.text
        val insertAt = safeViews.etTextContent.selectionEnd.coerceIn(0, editable.length)
        editable.insert(insertAt, result)
        safeViews.etTextContent.setSelection(insertAt + result.length)
    }

    /**
     * Apply line numbers to text content.
     * @param text Raw text content
     * @param showLineNumbers Whether to add line numbers
     * @param startLineNumber Starting line number (1-based)
     */
    private fun applyLineNumbers(
        text: String,
        showLineNumbers: Boolean,
        startLineNumber: Int
    ): String {
        if (!showLineNumbers || text.isEmpty()) return text
        return LineNumberedText.of(text, startLineNumber).display
    }

    fun nextPage() {
        val pager = textFilePager ?: return
        if (!pager.hasNextPage()) return

        // Stop TTS when changing pages
        ttsManager?.stop()

        coroutineScope.launch(ioDispatcher) {
            val pageText = pager.readPage(pager.currentPage + 1)
            originalTextWithoutNumbers = pageText

            val settings = settingsRepository.getSettings().first()
            val startLine = pager.getStartLineNumber(pager.currentPage)

            withContext(Dispatchers.Main) {
                renderPageContent(pageText, settings.showTextLineNumbers, startLine)
                safeViews.textScrollView.scrollTo(0, 0)
                updatePageIndicator()
            }
        }
    }

    fun previousPage() {
        val pager = textFilePager ?: return
        if (!pager.hasPreviousPage()) return

        // Stop TTS when changing pages
        ttsManager?.stop()

        coroutineScope.launch(ioDispatcher) {
            val pageText = pager.readPage(pager.currentPage - 1)
            originalTextWithoutNumbers = pageText

            val settings = settingsRepository.getSettings().first()
            val startLine = pager.getStartLineNumber(pager.currentPage)

            withContext(Dispatchers.Main) {
                renderPageContent(pageText, settings.showTextLineNumbers, startLine)
                safeViews.textScrollView.scrollTo(0, 0)
                updatePageIndicator()
            }
        }
    }

    /** Reopen current file with a different encoding. */
    fun reopenWithEncoding(charset: Charset) {
        val file = currentLocalFile ?: return
        val media = currentFile ?: return

        // Re-read replaces the buffer TTS is speaking; stop first.
        ttsManager?.stop()
        closePager()
        // closePager forgets the file, yet saving, sharing and the next re-open still need it.
        currentLocalFile = file
        currentCharset = charset

        coroutineScope.launch {
            // Held outside the IO block: a cancellation on the way back must not drop an open file.
            var opened: TextFilePager? = null
            try {
                withContext(ioDispatcher) { opened = openUnlessBinary(file, charset) }
                // Another file or another encoding may have been chosen while this one was probed.
                if (currentFile === media && currentCharset == charset && textFilePager == null) {
                    safeViews.tvTextEncodingIndicator.text = charset.name()
                    val pager = opened
                    if (pager == null) showReopenRefusal() else showReopenedPager(pager)
                }
            } catch (e: IOException) {
                Timber.e(e, "TextViewerManager: Failed to reopen with charset=$charset")
                callback.showError(context.getString(R.string.text_file_reopen_failed))
            } finally {
                opened?.takeIf { it !== textFilePager }?.close()
            }
        }
    }

    /** @return null when [file] read as [charset] is binary data. */
    private fun openUnlessBinary(file: java.io.File, charset: Charset): TextFilePager? =
        if (BinaryContentDetector.isBinaryFile(file, charset)) {
            null
        } else {
            TextFilePager(file, charset).apply { open() }
        }

    private fun showReopenRefusal() {
        if (isEditorOpen()) exitEditMode()
        originalTextWithoutNumbers = ""
        contentNotices.refuse()
    }

    private suspend fun showReopenedPager(pager: TextFilePager) {
        textFilePager = pager
        contentNotices.lift()
        showPage(pager, 0)
        // The page read suspends; another file may have taken the viewer meanwhile.
        if (textFilePager !== pager) return
        safeViews.textScrollView.scrollTo(0, 0)
        viewerLoader.applyPagingChrome(pager)
    }

    /** Read [page] of [pager] and put it on screen; nothing happens once the pager has been replaced. */
    private suspend fun showPage(pager: TextFilePager, page: Int) {
        val loaded = try {
            withContext(ioDispatcher) {
                pager.readPageIfOpen(page)?.let { text ->
                    Triple(text, pager.getStartLineNumber(page), settingsRepository.getSettings().first())
                }
            }
        } catch (e: IOException) {
            Timber.w(e, "TextViewerManager: page $page could not be read")
            null
        }
        if (loaded == null || textFilePager !== pager) return
        val (text, startLine, settings) = loaded
        originalTextWithoutNumbers = text
        renderPageContent(text, settings.showTextLineNumbers, startLine)
        updatePageIndicator()
    }

    /** Get the list of supported charsets for the encoding picker. */
    fun getSupportedCharsets(): List<Pair<String, Charset>> = CharsetDetector.SUPPORTED_CHARSETS

    /** Get current charset name for display. */
    fun getCurrentCharsetName(): String = currentCharset.name()

    private fun updatePageIndicator() {
        val pager = textFilePager ?: return
        val current = pager.currentPage + 1
        val total = pager.getEstimatedPageCount()

        val indicatorText = if (pager.isFullyIndexed()) {
            context.getString(R.string.text_page_indicator, current, total)
        } else {
            context.getString(R.string.text_page_indicator_estimated, current, total)
        }
        safeViews.tvTextPageIndicator.text = indicatorText
        safeViews.btnTextPagePrev.isEnabled = pager.hasPreviousPage()
        safeViews.btnTextPageNext.isEnabled = pager.hasNextPage()
        safeViews.btnTextPagePrev.alpha = if (pager.hasPreviousPage()) 1f else 0.3f
        safeViews.btnTextPageNext.alpha = if (pager.hasNextPage()) 1f else 0.3f
    }

    private fun closePager() {
        searchManager.invalidate()
        textFilePager?.close()
        textFilePager = null
        currentLocalFile = null
    }

    /** Release all resources. Call from Activity onDestroy. */
    fun release() {
        flushUnsavedDraft()
        fontScaleLoadJob?.cancel()
        fontScaleLoadJob = null
        editorControlsJob.cancel()
        forgetUploadedNote()
        closePager()
        ttsManager?.release()
        ttsManager = null
        undoRedoManager?.detach()
        undoRedoManager = null
        autoSaveManager?.stopAutoSave()
        autoSaveManager = null
    }

    private fun confirmUnsavedEditorText(onSave: () -> Unit, onDiscard: () -> Unit) {
        val activity = context as? Activity
        if (activity == null) {
            // Without a window for the question the text is kept: the editor stays open.
            Timber.w("text editor host is not an Activity - cannot confirm discarding unsaved text")
            return
        }
        DrawUnsavedCloseDialog.show(activity, deletesFile = false, onSave = onSave, onDiscard = onDiscard)
    }

    /** Persist any unsaved editor text immediately before leaving or pausing the host. */
    fun flushUnsavedDraft() {
        if (isEditorOpen()) editorModeController.flushUnsavedDraft()
    }

    /** Close text viewer triggered by back button press. Performs complete cleanup for text file viewer (NOT for OCR results). This ensures single back-press exits, not double. Called from PlayerLifecycleManager.setupBackPressHandler() when back is pressed while text viewer is active. */
    fun closeTextViewerFromBackPress() {
        flushUnsavedDraft()
        if (currentFile != null) {
            fontScaleLoadJob?.cancel()
            fontScaleLoadJob = null
            ttsManager?.stop()
            forgetUploadedNote()
            closePager()
            safeViews.textViewerContainer.isVisible = false
            safeViews.textScrollView.isVisible = false
            safeViews.textPageNavigation.isVisible = false
            safeViews.tvTextContent.text = ""
            currentFile = null
            // NOTE: Do NOT call exitFullscreenMode() here - it only adjusts UI state.
            // Back handler will call exitPlayerWithAudioCheck() to actually navigate back.
        }
    }

    // ===== H.2: Rich rendering & reader UI methods =====

    /** Toggle markdown rendering for .md files. Switches between raw text and Markwon-rendered view, then reloads current page. */
    fun toggleMarkdownRendering() {
        markdownRendered = !markdownRendered
        coroutineScope.launch(ioDispatcher) {
            settingsRepository.updateSettings { it.copy(markdownRendered = markdownRendered) }
        }
        reloadCurrentPage()
    }

    /** Apply reader theme (background & text color) to the text viewer. Saves preference to settings. */
    fun applyReaderTheme(theme: TextReaderTheme) {
        followsSystemTheme = false
        currentReaderTheme = theme
        persistReaderTheme(theme.name)
        applyThemeToViews()
    }

    /** Return to following the app dark-mode setting and save SYSTEM as the preference. */
    fun applySystemReaderTheme() {
        followsSystemTheme = true
        currentReaderTheme = resolveTheme(SYSTEM_READER_THEME)
        persistReaderTheme(SYSTEM_READER_THEME)
        applyThemeToViews()
    }

    private fun persistReaderTheme(name: String) {
        coroutineScope.launch(ioDispatcher) {
            settingsRepository.updateSettings { it.copy(textReaderTheme = name) }
        }
    }

    /** Get current reader theme. */
    fun getCurrentTheme(): TextReaderTheme = currentReaderTheme

    fun isFollowingSystemTheme(): Boolean = followsSystemTheme

    private fun resolveStoredTheme(name: String): TextReaderTheme {
        followsSystemTheme = TextReaderTheme.entries.none { it.name.equals(name, ignoreCase = true) }
        return resolveTheme(name)
    }

    /** Resolve reader theme by name. "SYSTEM" picks DARK or LIGHT based on the device dark-mode setting; any unrecognized name also falls back to the system default. */
    private fun resolveTheme(name: String): TextReaderTheme {
        if (name.equals(SYSTEM_READER_THEME, ignoreCase = true)) {
            val isNight = (
                context.resources.configuration.uiMode
                    and Configuration.UI_MODE_NIGHT_MASK
                ) == Configuration.UI_MODE_NIGHT_YES
            return if (isNight) TextReaderTheme.DARK else TextReaderTheme.LIGHT
        }
        return TextReaderTheme.entries.find { it.name.equals(name, ignoreCase = true) }
            ?: resolveTheme(SYSTEM_READER_THEME)
    }

    /** Toggle TTS read-aloud for current page text. */
    fun toggleReadAloud() {
        if (ttsManager == null) {
            ttsManager = TtsReadAloudManager(context) { state ->
            }
        }
        ttsManager?.toggle(originalTextWithoutNumbers)
    }

    private fun isMarkdownFile(): Boolean {
        val ext = currentFile?.path?.substringAfterLast('.', "")?.lowercase() ?: ""
        return ext == "md" || ext == "markdown" || ext == "mdown"
    }

    private fun isMarkdownRenderingOn(): Boolean = isMarkdownFile() && markdownRendered

    private fun getFileExtension(): String =
        currentFile?.path?.substringAfterLast('.', "")?.lowercase() ?: ""

    private fun applyThemeToViews() {
        safeViews.tvTextContent.setBackgroundColor(currentReaderTheme.bgColor)
        safeViews.tvTextContent.setTextColor(currentReaderTheme.textColor)
        safeViews.textScrollView.setBackgroundColor(currentReaderTheme.bgColor)
    }

    /** Render page content with Markwon, syntax highlighting, and theme applied. */
    private fun renderPageContent(
        pageText: String,
        showLineNumbers: Boolean,
        startLineNumber: Int
    ) {
        // A highlight still computing for the previous page must not overwrite this one.
        highlightJob?.cancel()
        searchManager.onPageReplaced()
        announceUnreadableBytes()
        when {
            // S0189: leave the viewer blank for empty files (new notes start blank). The
            // previous "File is empty" placeholder leaked into the editor as initial text.
            pageText.isEmpty() -> safeViews.tvTextContent.text = ""
            // Match offsets point into the source, so a page with matches is shown as source.
            isMarkdownRenderingOn() && !searchManager.hasMatches -> {
                markwon.setMarkdown(safeViews.tvTextContent, pageText)
                applyThemeToViews()
            }
            else -> renderSource(pageText, showLineNumbers, startLineNumber)
        }
    }

    private fun renderSource(pageText: String, showLineNumbers: Boolean, startLineNumber: Int) {
        val numbers = if (showLineNumbers) LineNumberedText.of(pageText, startLineNumber) else null
        val displayText = numbers?.display ?: pageText
        val page = textFilePager?.currentPage ?: 0
        safeViews.tvTextContent.text = displayText
        applyThemeToViews()
        searchManager.onSourceRendered(page, numbers)

        val ext = getFileExtension()
        if (!syntaxHighlightingEnabled || !SyntaxHighlighter.isSupported(ext)) return
        val palette = com.sza.fastmediasorter.utils.SyntaxPalette.forBackground(currentReaderTheme.bgColor)
        // Plain text first, spans once computed: up to 100k chars of regex passes stay off the UI thread.
        highlightJob = coroutineScope.launch(Dispatchers.Main) {
            val highlighted = withContext(Dispatchers.Default) {
                SyntaxHighlighter.highlight(displayText, ext, palette)
            }
            if (highlighted != null) {
                safeViews.tvTextContent.text = highlighted
                searchManager.onSourceRendered(page, numbers)
            }
        }
    }

    private fun announceUnreadableBytes() {
        val pager = textFilePager ?: return
        if (pager.hasDecodingErrors(pager.currentPage)) {
            contentNotices.announceUnreadableBytes(currentFile?.path.orEmpty(), pager.charset)
        }
    }

    private fun reloadCurrentPage() {
        val pager = textFilePager ?: return
        coroutineScope.launch { showPage(pager, pager.currentPage) }
    }

    /**
     * S1549: re-render the held page after a layout re-inflate - the pager, page index and editor
     * buffer live in this instance, only the views it renders into were replaced.
     * The host can restore its command panel before the editor asks it to refresh availability.
     */
    fun rerenderAfterRebind(beforeEditorReattach: () -> Unit = {}) {
        // The new tree's search panel is closed, so the old matches must not stay painted without it.
        searchManager.invalidate()
        val snapshot = pendingRebindSnapshot
        pendingRebindSnapshot = null
        if (snapshot?.isViewerVisible == true) {
            rebindStateManager.applyVisibility(safeViews, snapshot)
            applyTextFontSize()
            // The re-inflated text view is empty and a refused file has no pager to refill it.
            if (contentNotices.isRefused) contentNotices.refuse()
        }
        if (textFilePager != null) {
            reloadCurrentPage()
            updatePageIndicator()
        }
        val editorText = snapshot?.takeIf { it.isViewerVisible }?.editorText ?: return
        beforeEditorReattach()
        editorModeController.reattachEditor(
            text = editorText,
            selectionStart = snapshot.selectionStart,
            selectionEnd = snapshot.selectionEnd,
            isChecklistMode = snapshot.isChecklistMode,
        )
    }

    // ===== H.3: Editor enter/exit/save =====

    /** S0189: signal that edit mode should be activated automatically once text content loads. Called by [PlayerActivity] when launched with [PlayerActivity.EXTRA_TEXT_EDIT_MODE_ON_OPEN]. */
    fun setAutoOpenEditMode(enabled: Boolean, onlyForPath: String? = null) {
        autoOpenEditMode = enabled
        autoOpenEditPath = onlyForPath
    }

    /** Enter text edit mode. [autoOpen] distinguishes automatic (S0189 create flow) from manual entry. */
    private val editorModeController: TextEditorModeController by lazy {
        TextEditorModeController(
            context = context,
            safeViews = safeViews,
            coroutineScope = coroutineScope,
            settingsRepository = settingsRepository,
            networkFileManager = networkFileManager,
            actionPanelManager = currentActionPanel,
            findReplaceManager = findReplaceManager,
            checklistManager = checklistManager,
            dirtyTracker = dirtyTracker,
            editContentFlow = editContentFlow,
            dirtyTextWatcher = dirtyTextWatcher,
            defaultTextFontSizeSp = defaultTextFontSizeSp(),
            getCurrentFile = { currentFile },
            getOriginalTextWithoutNumbers = { originalTextWithoutNumbers },
            setOriginalTextWithoutNumbers = { originalTextWithoutNumbers = it },
            getTextFilePager = { textFilePager },
            getAutoSaveManager = { autoSaveManager },
            setAutoSaveManager = { autoSaveManager = it },
            getAutoFitFontManager = { autoFitFontManager },
            setAutoFitFontManager = { autoFitFontManager = it },
            getUndoRedoManager = { undoRedoManager },
            setUndoRedoManager = { undoRedoManager = it },
            applyLineNumbers = ::applyLineNumbers,
            onFileSaved = ::refreshPagerAfterSave,
            showError = callback::showError,
            ioDispatcher = ioDispatcher,
            loadingIndicatorCoordinator = loadingIndicatorCoordinator,
            activeNoteDraftStore = activeNoteDraftStore,
            isDeferredNote = { path ->
                val entry = path.takeIf { it.isNotBlank() }?.let { textNoteStagingRegistry?.lookup(java.io.File(it)) }
                entry != null && entry.uploadedName == null
            },
            deferredNoteInfo = { path ->
                path.takeIf { it.isNotBlank() }?.let { nonBlank ->
                    textNoteStagingRegistry?.lookup(java.io.File(nonBlank))
                        ?.let { entry -> entry.targetParentPath to entry.intendedName }
                }
            },
        ).also {
            it.onEditorVisibilityChanged = {
                updateCloseButtonVisibility(showHostCommandPanel)
                callback.onEditorVisibilityChanged()
            }
        }
    }

    internal fun enterEditMode(autoOpen: Boolean = false) {
        if (contentNotices.refuseAction()) return
        textFilePager?.takeIf { it.isSinglePage() && it.hasDecodingErrors(0) }
            ?.let { contentNotices.repeatUnreadableBytes(it.charset) }
        editorModeController.enterEditMode(autoOpen)
    }

    /** The editor saves UTF-8, so the paged copy takes the saved bytes and its offsets are rebuilt. */
    private fun reportTextSaved(path: String, content: String) =
        callback.onTextFileSaved(path, content.toByteArray(Charsets.UTF_8).size.toLong())

    private suspend fun refreshPagerAfterSave(content: String) {
        currentFile?.path?.let { reportTextSaved(it, content) }
        val pager = textFilePager ?: return
        try {
            withContext(ioDispatcher) {
                pager.charset = Charsets.UTF_8
                pager.replaceCachedContents(content.toByteArray(Charsets.UTF_8))
            }
        } catch (e: IOException) {
            Timber.w(e, "TextViewerManager: the saved text could not refresh the paged copy")
        }
        currentCharset = Charsets.UTF_8
        safeViews.tvTextEncodingIndicator.text = Charsets.UTF_8.name()
    }

    /** S0189: after a successful Save of a new note, append the resulting file directly to [com.sza.fastmediasorter.core.cache.MediaFilesCacheManager] for its resource. Browse's `onResume` Reconciler (S0242 Phase 03) sees no pending journal entry for the new note, so the cache append is the canonical signal - the new entry appears in the Browse list on next resume without triggering a full network rescan. Skipped for non-staged edits (the file already exists in the resource list). */
    private fun cacheNewlySavedNote(
        outcome: com.sza.fastmediasorter.domain.usecase.SaveTextNoteUseCase.SaveOutcome,
        content: String,
        stagedBeforeSave: com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry.StagedEntry?,
    ) {
        val fromPath = currentFile?.path.orEmpty()
        coroutineScope.launch { TextFontScalePrefs.move(context, fromPath, outcome.finalPath, ioDispatcher) }
        val resourceId = currentFile?.resourceId
        // Only act for a deferred-staged note. For arbitrary text-file edits the cache list
        // already contains this file - adding again would create a duplicate.
        // An uploaded entry means a repeated Save, and addFile does not deduplicate.
        if (resourceId == null || stagedBeforeSave == null || stagedBeforeSave.uploadedName != null) return
        // A failed upload leaves the entry unuploaded, so a repeated Save reaches this point again with the
        // same path; addFile does not deduplicate, so the path is checked against the cache first.
        val alreadyCached = com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
            .getCachedList(resourceId)
            ?.any { it.path == outcome.finalPath } == true
        if (alreadyCached) return
        val newFile = com.sza.fastmediasorter.domain.model.MediaFile(
            name = outcome.finalName,
            path = outcome.finalPath,
            type = com.sza.fastmediasorter.domain.model.MediaType.TEXT,
            size = content.toByteArray(Charsets.UTF_8).size.toLong(),
            createdDate = System.currentTimeMillis(),
            lastModified = System.currentTimeMillis(),
            resourceId = resourceId,
        )
        com.sza.fastmediasorter.core.cache.MediaFilesCacheManager.addFile(resourceId, newFile)
    }

    private fun handleNoteCommitted(
        oldPath: String,
        outcome: com.sza.fastmediasorter.domain.usecase.SaveTextNoteUseCase.SaveOutcome,
        content: String,
    ) {
        val localPath = outcome.editableLocalPath ?: outcome.finalPath.takeIf { outcome.isLocalSaveOnly }
        // Only an overwrite of the listed file changes its row; a new or renamed one has no row to update.
        if (currentFile?.path == outcome.finalPath) reportTextSaved(outcome.finalPath, content)
        if (localPath != null) {
            currentLocalFile = java.io.File(localPath)
            currentFile = currentFile?.copy(name = outcome.finalName, path = localPath)
        }
        editorModeController.onNoteSaved(oldPath, localPath ?: outcome.finalPath, content)
    }

    // The registry is process-wide: left behind, an uploaded entry would send a later local file saved at
    // the same staging path to the server.
    private fun forgetUploadedNote() {
        val file = currentLocalFile ?: return
        if (textNoteStagingRegistry?.lookup(file)?.uploadedName != null) textNoteStagingRegistry.unregister(file)
    }

    /** S0189: pre-fill name for the save-with-rename dialog. Network staging files are stored on disk as `<resourceId>_<intendedName>` to keep entries unique inside the shared `Downloads/FastMediaSorter/notes/` directory; without this lookup the resource-id prefix leaks into the SMB/FTP/SFTP/Cloud upload as the final filename. Falls back to the on-disk name for non-registered (already-saved or arbitrary) text files. */
    private fun saveDialogDefaultName(localFile: java.io.File): String {
        val stagedNote = textNoteStagingRegistry?.lookup(localFile)
        val baseName = stagedNote?.intendedName ?: localFile.name
        return if (checklistManager.isChecklistMode) {
            CaptureFileNamer.replaceAutoPrefix(
                fileName = baseName,
                from = CaptureFileNamer.CaptureKind.TEXT,
                to = CaptureFileNamer.CaptureKind.LIST,
            )
        } else {
            baseName
        }
    }

    // The flow writes only the file it is given. For a remote file that is a disposable cache copy, so unless
    // the staging registry knows where to upload it, the save has to take the path that uploads.
    private fun saveFlowForOpenFile(): TextEditorSaveFlow? {
        val isStaged = currentLocalFile?.let { textNoteStagingRegistry?.lookup(it) } != null
        val isRemote = currentFile?.path?.let(networkFileManager::isRemotePath) == true
        return saveFlow?.takeUnless { isRemote && !isStaged }
    }

    private fun exitEditMode() = editorModeController.exitEditMode()

    private fun saveEditedText(onSuccess: () -> Unit) {
        val handled = editorModeController.saveContentDocument(canWriteCurrentDocument, allowCopy = false) {
            exitEditMode()
            onSuccess()
        }
        if (!handled) editorModeController.saveEditedText(onSuccess)
    }

    // ===== Scroll helpers =====

    fun scrollDown() {
        val scrollView = safeViews.textScrollView
        scrollView.smoothScrollBy(0, scrollView.height)
    }

    fun scrollUp() {
        val scrollView = safeViews.textScrollView
        scrollView.smoothScrollBy(0, -scrollView.height)
    }

    fun handleMouseWheelScroll(verticalScroll: Float) {
        // Negative because scroll down is negative in MotionEvent
        // Multiply by 100 for reasonable scroll speed
        safeViews.textScrollView.smoothScrollBy(0, (verticalScroll * -100).toInt())
    }

    // ===== Translation public API - delegated =====

    /** Force enable translation and translate current text. Used when settings are changed via long-press dialog. */
    fun forceTranslate() {
        if (contentNotices.refuseAction()) return
        translationOverlayManager.forceTranslate { originalTextForTranslation() }
    }

    fun updateCloseButtonVisibility(showCommandPanel: Boolean) {
        showHostCommandPanel = showCommandPanel
        // The viewer close button would cover the editor's Cancel in fullscreen.
        safeViews.btnCloseTextViewer.isVisible = !showCommandPanel && !isEditorOpen()
    }

    private fun updateTranslateButtonTint(enabled: Boolean) {
        // Use alpha instead of imageTintList: tinting with a solid colour destroys
        // the LanguageBadgeDrawable text, making the badge appear as a solid block.
        safeViews.btnTranslateTextCmd.alpha = if (enabled) 1.0f else 0.55f
    }

    fun updateTranslationButtonIcon(sourceLang: String, targetLang: String) {
        // Clear XML tint first - otherwise selector_player_button_tint (white)
        // colours the entire drawable and makes the badge text invisible.
        safeViews.btnTranslateTextCmd.imageTintList = null
        val drawable = LanguageBadgeDrawable(context, sourceLang, targetLang)
        safeViews.btnTranslateTextCmd.setImageDrawable(drawable)
        safeViews.btnTranslateTextCmd.alpha =
            if (translationOverlayManager.isEnabled) 1.0f else 0.55f
    }

    // ===== OCR / translated text display =====

    fun displayOcrText(text: String) {
        ttsManager?.stop()
        currentFile = null
        contentNotices.reset()
        originalTextWithoutNumbers = text
        ocrDisplayManager.displayOcrText(text)
    }

    fun hideOcrText() {
        ttsManager?.stop()
        currentFile = null
        ocrDisplayManager.hideOcrText()
    }

    fun displayTranslatedText(text: String) {
        ttsManager?.stop()
        currentFile = null
        contentNotices.reset()
        ocrDisplayManager.displayTranslatedText(text)
    }

    /** Search the whole file and bring the first match at or after the shown page on screen. */
    suspend fun searchText(query: String, options: TextSearchOptions): TextSearchStatus =
        searchManager.search(query, options)

    suspend fun stepSearch(forward: Boolean): TextSearchStatus = searchManager.step(forward)

    fun clearSearch() = searchManager.clear()

    fun scrollToTop() = searchManager.scrollToTop()

    fun scrollToBottom() = searchManager.scrollToBottom()

    // ===== Private helpers =====

    /**
     * S0459: open the unified «Send to..» menu for [text] (text/plain). Routed from the editor
     * toolbar's single outbound action; the menu's receiver registry self-gates (system Share,
     * Keep-text, Email, ..), so this surface no longer owns per-target wiring.
     */
    private fun openSendToMenuForText(text: String) {
        val activity = context as? androidx.fragment.app.FragmentActivity ?: run {
            Timber.w("text editor host is not a FragmentActivity - cannot open send-to menu")
            return
        }
        val sendToMenuManager = dagger.hilt.android.EntryPointAccessors
            .fromApplication(context.applicationContext, SendToMenuEntryPoint::class.java)
            .sendToMenuManager()
        // The snapshot is taken at the tap; the disk checks below run later, off Main.
        val openFile = currentLocalFile
        val openMedia = currentFile
        val exportChecklist = isShareableChecklist()
        coroutineScope.launch {
            // A text-only payload hides every file receiver (Print, Email, messengers); carrying the saved
            // file as well gives this menu the same receivers as the player's top-bar «Send to..».
            val (localFile, localUri) = withContext(ioDispatcher) {
                val file = openFile?.takeIf { it.isFile }
                file to file?.let { buildLocalShareUri(it) }
            }
            val content = com.sza.fastmediasorter.core.share.ShareableContent(
                uris = listOfNotNull(localUri),
                mime = "text/plain",
                mediaType = com.sza.fastmediasorter.domain.model.MediaType.TEXT,
                text = text,
                displayName = localFile?.name ?: openMedia?.name,
                mediaFile = localFile?.takeIf { localUri != null }?.let { openMedia?.copy(path = it.absolutePath) },
                noteIsChecklist = exportChecklist,
            )
            val settings = settingsRepository.getSettings().first()
            sendToMenuManager.show(activity, content, settings, onPickResource = callback.sendToPickResource())
        }
    }

    private fun buildLocalShareUri(file: java.io.File): android.net.Uri? = try {
        androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    } catch (e: IllegalArgumentException) {
        Timber.w("SendTo: FileProvider URI failed for %s: %s", file.path, e.message)
        null
    }

    /** True while the text editor panel replaces the read-only text view. */
    fun isEditorOpen(): Boolean = safeViews.textEditContainer.isVisible

    private fun isCurrentNote(): Boolean =
        com.sza.fastmediasorter.util.NotesFolderPolicy.isNotePath(currentFile?.path.orEmpty())

    /** S4676: the editor's actions live in the player's overflow menu; no-op while the editor is closed. */
    fun addEditorOverflowItems(menu: android.view.Menu) {
        if (isEditorOpen()) actionPanelManager.addOverflowItems(menu)
    }

    /**
     * Copy/Move read the file on disk, never the editor buffer, so a dirty buffer is saved in place
     * first (no rename dialog: a renamed file would leave the transfer on the old one). A move also
     * takes the file out from under the editor, hence [closeEditor].
     */
    fun commitEditorBeforeTransfer(closeEditor: Boolean, proceed: () -> Unit) {
        if (isEditorOpen()) checklistManager.commitPendingInlineEdit()
        when {
            !isEditorOpen() -> proceed()
            dirtyTracker.isDirty.value -> saveEditedText(proceed)
            else -> {
                if (closeEditor) exitEditMode()
                proceed()
            }
        }
    }

    /** Text a «Send to..» payload carries for text receivers: the editor buffer while editing, else the shown text. */
    fun shareableText(): String? {
        val text = if (isEditorOpen()) {
            checklistManager.commitPendingInlineEdit()
            safeViews.etTextContent.text.toString()
        } else {
            originalTextForTranslation()
        }
        return text.ifBlank { null }
    }

    /** Whether the current text payload should export as a checklist to Google Keep (S5285). */
    fun isShareableChecklist(): Boolean {
        if (isEditorOpen()) {
            return checklistManager.isChecklistMode
        }
        val text = originalTextForTranslation()
        return text.isNotBlank() &&
            com.sza.fastmediasorter.domain.notes.NoteChecklistCodec.isChecklistDocument(text)
    }

    /** Returns the text to translate: original page text without line numbers, or displayed text. */
    private fun originalTextForTranslation(): String =
        if (contentNotices.isRefused) {
            "" // The view holds the refusal, not the file.
        } else {
            originalTextWithoutNumbers.ifBlank { safeViews.tvTextContent.text.toString() }
        }

    /** S0459: app-scoped accessor for [SendToMenuManager] (Singleton) from the manually-built viewer. */
    @dagger.hilt.EntryPoint
    @dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
    internal interface SendToMenuEntryPoint {
        fun sendToMenuManager(): com.sza.fastmediasorter.ui.share.SendToMenuManager
    }
}
