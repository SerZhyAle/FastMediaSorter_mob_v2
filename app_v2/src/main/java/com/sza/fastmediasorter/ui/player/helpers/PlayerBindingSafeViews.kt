package com.sza.fastmediasorter.ui.player.helpers

import android.view.View
import android.view.ViewStub
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.IdRes
import androidx.cardview.widget.CardView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.google.android.material.button.MaterialButton
import com.github.chrisbanes.photoview.PhotoView
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader

class PlayerBindingSafeViews private constructor(
    private var root: View,
    private var binding: ActivityPlayerUnifiedBinding?,
) {
    /** Primary use: wrap a generated player binding (full unified layout). */
    constructor(binding: ActivityPlayerUnifiedBinding) : this(binding.root, binding)

    /** S0380: wrap any layout root (e.g. a trimmed specialized standalone layout) by id lookup. */
    constructor(root: View) : this(root, null)

    /**
     * S1549: aim every accessor at a freshly inflated hierarchy. Every property here resolves on
     * read, so one instance shared by a manager and its delegates re-points all of them at once -
     * which is what lets a re-inflate keep the holders (and their live state) alive. The generated
     * binding is dropped because its fields belong to the discarded tree; lookups fall back to
     * [root], as they already do for every trimmed standalone layout.
     */
    fun rebindRoot(newRoot: View) {
        root = newRoot
        binding = null
    }

    private fun <T : View> required(@IdRes id: Int): T {
        return root.findViewById(id)
            ?: error("Required view not found: id=$id")
    }

    private fun <T : View> required(view: T?, @IdRes id: Int): T {
        return view ?: root.findViewById(id)
        ?: error("Required view not found: id=$id")
    }

    internal fun <T : View> findNullable(@IdRes id: Int): T? {
        return root.findViewById(id)
    }

    private fun ensureLyricsInflated() {
        val exists = findNullable<View>(R.id.lyricsViewerContainer)
        if (exists != null) return
        findNullable<ViewStub>(R.id.lyricsViewerStub)?.inflate()
    }

    /**
     * S0380: set visibility only if the view exists in the current layout root. Lets shared managers
     * reset cross-type views (e.g. pdf/epub controls) that a trimmed specialized layout omits,
     * without crashing the way a `required(...)` accessor would.
     */
    fun setVisibleIfPresent(@IdRes id: Int, visible: Boolean) {
        findNullable<View>(id)?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    val topCommandPanel: LinearLayout get() = required(binding?.topCommandPanel, R.id.topCommandPanel)
    val btnRenameCmd: ImageButton get() = required(binding?.btnRenameCmd, R.id.btnRenameCmd)
    val btnOverflowMenu: ImageButton get() = required(binding?.btnOverflowMenu, R.id.btnOverflowMenu)
    val btnEditCmd: ImageButton get() = required(binding?.btnEditCmd, R.id.btnEditCmd)
    val btnSaveFrameCmd: ImageButton get() = required(R.id.btnSaveFrameCmd)
    val btnPrintCmd: ImageButton get() = required(R.id.btnPrintCmd)
    // S0217: inline accessors for image-edit commands (root-lookup - added to XML post-binding)
    val btnOpenInSeparateWindowCmd: ImageButton get() = required(R.id.btnOpenInSeparateWindowCmd)
    val btnCropCmd: ImageButton get() = required(R.id.btnCropCmd)
    val btnCropToFileCmd: ImageButton get() = required(R.id.btnCropToFileCmd)
    val btnCompressCopyCmd: ImageButton get() = required(R.id.btnCompressCopyCmd)
    val btnDrawOverlayCmd: ImageButton get() = required(R.id.btnDrawOverlayCmd)
    val btnUndoCmd: ImageButton get() = required(binding?.btnUndoCmd, R.id.btnUndoCmd)
    val btnLyricsCmd: ImageButton get() = required(binding?.btnLyricsCmd, R.id.btnLyricsCmd)
    val btnSearchYoutubeMusicCmd: ImageButton get() = required(binding?.btnSearchYoutubeMusicCmd, R.id.btnSearchYoutubeMusicCmd)
    val btnRotationToggleCmd: ImageButton get() = required(R.id.btnRotationToggleCmd)
    val btnCastCmd: ImageButton get() = required(R.id.btnCastCmd)
    val vrLaunchBadgeContainer: LinearLayout get() = required(R.id.vrLaunchBadgeContainer)
    val ivVrLaunchBadgeIcon: ImageView get() = required(R.id.ivVrLaunchBadgeIcon)
    val tvVrLaunchBadgeText: TextView get() = required(R.id.tvVrLaunchBadgeText)
    val progressVrLaunchBadge: ProgressBar get() = required(R.id.progressVrLaunchBadge)
    val vrLaunchPromptCard: LinearLayout get() = required(R.id.vrLaunchPromptCard)
    val tvVrLaunchPromptMessage: TextView get() = required(R.id.tvVrLaunchPromptMessage)
    val btnVrLaunchPromptOpenSettings: TextView get() = required(R.id.btnVrLaunchPromptOpenSettings)
    val btnVrLaunchPromptDismiss: TextView get() = required(R.id.btnVrLaunchPromptDismiss)

    val btnGoogleLensPdfCmd: ImageButton get() = required(binding?.btnGoogleLensPdfCmd, R.id.btnGoogleLensPdfCmd)
    val btnPdfThumbnailsCmd: ImageButton get() = required(binding?.btnPdfThumbnailsCmd, R.id.btnPdfThumbnailsCmd)
    val btnOcrPdfCmd: TextView get() = required(binding?.btnOcrPdfCmd, R.id.btnOcrPdfCmd)
    val btnTranslatePdfCmd: ImageButton get() = required(binding?.btnTranslatePdfCmd, R.id.btnTranslatePdfCmd)
    val btnSearchPdfCmd: ImageButton get() = required(binding?.btnSearchPdfCmd, R.id.btnSearchPdfCmd)
    val btnPdfTextSettingsCmd: ImageButton get() = required(binding?.btnPdfTextSettingsCmd, R.id.btnPdfTextSettingsCmd)

    val btnSearchTextCmd: ImageButton get() = required(binding?.btnSearchTextCmd, R.id.btnSearchTextCmd)
    val btnEditTextCmd: ImageButton get() = required(binding?.btnEditTextCmd, R.id.btnEditTextCmd)
    val btnTranslateTextCmd: ImageButton get() = required(binding?.btnTranslateTextCmd, R.id.btnTranslateTextCmd)
    val btnTextSettingsCmd: ImageButton get() = required(binding?.btnTextSettingsCmd, R.id.btnTextSettingsCmd)
    val btnCopyTextCmd: ImageButton get() = required(binding?.btnCopyTextCmd, R.id.btnCopyTextCmd)

    val btnSearchEpubCmd: ImageButton get() = required(binding?.btnSearchEpubCmd, R.id.btnSearchEpubCmd)
    val btnTranslateEpubCmd: ImageButton get() = required(binding?.btnTranslateEpubCmd, R.id.btnTranslateEpubCmd)
    val btnEpubTextSettingsCmd: ImageButton get() = required(binding?.btnEpubTextSettingsCmd, R.id.btnEpubTextSettingsCmd)
    val btnOcrEpubCmd: ImageButton get() = required(binding?.btnOcrEpubCmd, R.id.btnOcrEpubCmd)

    val btnTranslateImageCmd: ImageButton get() = required(binding?.btnTranslateImageCmd, R.id.btnTranslateImageCmd)
    val btnImageTextSettingsCmd: ImageButton get() = required(binding?.btnImageTextSettingsCmd, R.id.btnImageTextSettingsCmd)
    val btnOcrImageCmd: TextView get() = required(binding?.btnOcrImageCmd, R.id.btnOcrImageCmd)
    val btnGoogleLensImageCmd: ImageButton get() = required(binding?.btnGoogleLensImageCmd, R.id.btnGoogleLensImageCmd)

    val btnTranslateImage: ImageButton get() = required(R.id.btnTranslateImage)
    val btnGoogleLensImage: ImageButton get() = required(R.id.btnGoogleLensImage)
    val btnOcrImage: TextView get() = required(R.id.btnOcrImage)
    val pdfFullscreenOverlay: FrameLayout?
        get() = findNullable(R.id.pdfFullscreenOverlay)
    val pdfFullscreenPhotoView: PhotoView?
        get() = findNullable(R.id.pdfFullscreenPhotoView)
    val btnExitPdfFullscreen: ImageButton?
        get() = findNullable(R.id.btnExitPdfFullscreen)

    val audioMetadata: TextView get() = required(R.id.audioMetadata)
    val audioFileName: TextView get() = required(R.id.audioFileName)
    val audioFileInfo: TextView get() = required(R.id.audioFileInfo)
    val tvBackgroundMusicTrack: TextView get() = required(R.id.tvBackgroundMusicTrack)
    val tvCountdown: TextView get() = required(R.id.tvCountdown)

    val btnCloseLyricsViewer: ImageButton
        get() {
            ensureLyricsInflated()
            return required(R.id.btnCloseLyricsViewer)
        }

    val btnTranslateLyrics: ImageButton
        get() {
            ensureLyricsInflated()
            return required(R.id.btnTranslateLyrics)
        }

    val tvLyricsContent: TextView
        get() {
            ensureLyricsInflated()
            return required(R.id.tvLyricsContent)
        }

    val audioWaveParticleView: AudioWaveParticleView?
        get() = findNullable(R.id.audioWaveParticleView)
    val tvStreamTrackTitle: TextView?
        get() = findNullable(R.id.tvStreamTrackTitle)
    val tvStreamTrackArtist: TextView?
        get() = findNullable(R.id.tvStreamTrackArtist)

    val lyricsViewerContainerOrNull: View?
        get() = findNullable(R.id.lyricsViewerContainer)

    // Absent until the lyrics stub is inflated; the highlighter treats a missing one as nothing to scroll.
    val lyricsScrollViewOrNull: ScrollView?
        get() = findNullable(R.id.lyricsScrollView)

    val lyricsViewerContainer: FrameLayout
        get() {
            ensureLyricsInflated()
            return required(R.id.lyricsViewerContainer)
        }

    val searchPanel: LinearLayout get() = required(R.id.searchPanel)
    val epubReadAloudBar: View get() = required(R.id.epubReadAloudBar)
    val tvEpubReadAloudStatus: TextView get() = required(R.id.tvEpubReadAloudStatus)
    val btnEpubReadAloudPause: MaterialButton get() = required(R.id.btnEpubReadAloudPause)
    val btnEpubReadAloudStop: MaterialButton get() = required(R.id.btnEpubReadAloudStop)
    val etSearchQuery: EditText get() = required(R.id.etSearchQuery)
    val tvSearchCounter: TextView get() = required(R.id.tvSearchCounter)
    val btnSearchOptions: MaterialButton get() = required(R.id.btnSearchOptions)
    val btnSearchPrev: ImageButton get() = required(R.id.btnSearchPrev)
    val btnSearchNext: ImageButton get() = required(R.id.btnSearchNext)
    val btnCloseSearch: ImageButton get() = required(R.id.btnCloseSearch)

    // S0380: media/overlay views the OCR display toggles by visibility only. Nullable so a trimmed
    // standalone layout (which never triggers OCR) can omit them; resolved only on the full layout.
    val photoViewOrNull: View? get() = root.findViewById(R.id.photoView)
    val imageViewOrNull: View? get() = root.findViewById(R.id.imageView)
    val playerViewOrNull: View? get() = root.findViewById(R.id.playerView)

    // S0380: typed required accessors for the photo/gif/video/audio playback paths. Resolved via the
    // generated binding on the full unified layout (fast path) and via id lookup on a trimmed
    // standalone layout (root constructor → binding is null → falls through to root.findViewById).
    val playerView: androidx.media3.ui.PlayerView
        get() = required(binding?.playerView, R.id.playerView)
    val photoView: PhotoView
        get() = required(binding?.photoView, R.id.photoView)
    // Nullable: the dual-surface container is a config-variant view (absent in some layouts).
    /** S3702: the LETTERBOX-BARS layer; absent from the trimmed standalone layouts. */
    val dynamicBackgroundOrNull: ImageView? get() = findNullable(R.id.ivDynamicBackground)

    val photoDualSurfaceContainerOrNull: View?
        get() = root.findViewById(R.id.photoDualSurfaceContainer)
    val officeDocumentViewerContainerOrNull: View? get() = root.findViewById(R.id.officeDocumentViewerContainer)
    val translationLensOverlayOrNull: View? get() = root.findViewById(R.id.translationLensOverlay)
    val audioCoverArtViewOrNull: View? get() = root.findViewById(R.id.audioCoverArtView)
    val audioInfoOverlayOrNull: View? get() = root.findViewById(R.id.audioInfoOverlay)
    val epubWebViewOrNull: View? get() = root.findViewById(R.id.epubWebView)
    val progressBarOrNull: View? get() = root.findViewById(R.id.progressBar)

    // S0380: typed required accessors for the PDF/EPUB/Office document viewer paths. Resolved via
    // the generated binding on the full unified layout (fast path) and via id lookup on a trimmed
    // document standalone layout. Mirror the btnPdf*/btnEpub* extension properties one-to-one so the
    // decoupled PdfViewerManager / EpubViewerManager can use the root seam instead of `binding`.
    val imageView: ImageView get() = required(R.id.imageView)
    val playerProgressBar: ProgressBar get() = required(R.id.progressBar)
    val epubWebView: FrameLayout get() = required(R.id.epubWebView)
    val officeDocumentViewerContainer: FrameLayout get() = required(R.id.officeDocumentViewerContainer)
    val audioCoverArtView: ImageView get() = required(R.id.audioCoverArtView)
    val audioInfoOverlay: LinearLayout get() = required(R.id.audioInfoOverlay)
    val translationLensOverlay: com.sza.fastmediasorter.ui.player.views.TranslationOverlayView
        get() = required(R.id.translationLensOverlay)

    // PDF navigation controls (live in player_pdf_controls_overlay_content).
    val btnPdfPrevPage: ImageButton get() = required(R.id.btnPdfPrevPage)
    val btnPdfNextPage: ImageButton get() = required(R.id.btnPdfNextPage)
    val btnPdfHome: View get() = required(R.id.btnPdfHome)

    // Portrait keeps a zero-size hidden To end button and some hosts trim it, so it is looked up on demand.
    val btnPdfEndOrNull: ImageButton? get() = root.findViewById(R.id.btnPdfEnd)

    val btnPdfZoomIn: ImageButton get() = required(R.id.btnPdfZoomIn)
    val btnPdfZoomOut: ImageButton get() = required(R.id.btnPdfZoomOut)
    // Page indicator may be absent in single-page PDFs / trimmed layouts → nullable, matching old usage.
    val tvPdfPageIndicatorOrNull: TextView? get() = root.findViewById(R.id.tvPdfPageIndicator)

    // EPUB navigation controls (live in player_epub_controls_overlay_content).
    val btnEpubPrevChapter: ImageButton get() = required(R.id.btnEpubPrevChapter)
    val btnEpubNextChapter: ImageButton get() = required(R.id.btnEpubNextChapter)
    val btnEpubHome: View get() = required(R.id.btnEpubHome)
    val btnEpubToc: ImageButton get() = required(R.id.btnEpubToc)
    val btnEpubFontSizeDecrease: ImageButton get() = required(R.id.btnEpubFontSizeDecrease)
    val btnEpubFontSizeIncrease: ImageButton get() = required(R.id.btnEpubFontSizeIncrease)
    val tvEpubChapterIndicator: TextView get() = required(R.id.tvEpubChapterIndicator)

    val textViewerContainer: FrameLayout get() = required(R.id.textViewerContainer)
    val btnCloseTextViewer: ImageButton get() = required(R.id.btnCloseTextViewer)
    val textScrollView: ScrollView get() = required(R.id.textScrollView)
    val tvTextContent: TextView get() = required(R.id.tvTextContent)
    val textEditContainer: LinearLayout get() = required(R.id.textEditContainer)
    val etTextContent: EditText get() = required(R.id.etTextContent)
    // S0189: scroll container that hosts etTextContent in edit mode
    val textEditScrollView: ScrollView get() = required(R.id.textEditScrollView)
    // S0189: editor action buttons. Now live inside [editorToolbar] (top bar) instead of the
    // former bottom action panel - that panel was removed because the soft keyboard covered it
    // during edit. The dirty-state tint is applied to [editorToolbar] itself via actionPanelManager.
    val btnEditorSave: ImageButton get() = required(R.id.btnEditorSave)
    val btnEditorSaveClose: ImageButton get() = required(R.id.btnEditorSaveClose)
    val btnEditorSaveSend: ImageButton get() = required(R.id.btnEditorSaveSend)
    val btnEditorSendKeep: ImageButton get() = required(R.id.btnEditorSendKeep)
    val btnEditorMore: ImageButton get() = required(R.id.btnEditorMore)
    val btnEditorCancel: ImageButton get() = required(R.id.btnEditorCancel)

    // Page navigation
    val textPageNavigation: LinearLayout get() = required(R.id.textPageNavigation)
    val btnTextPagePrev: ImageButton get() = required(R.id.btnTextPagePrev)
    val btnTextPageNext: ImageButton get() = required(R.id.btnTextPageNext)
    val tvTextPageIndicator: TextView get() = required(R.id.tvTextPageIndicator)
    val tvTextEncodingIndicator: TextView get() = required(R.id.tvTextEncodingIndicator)

    // Editor toolbar
    val editorToolbar: LinearLayout get() = required(R.id.editorToolbar)
    val btnUndo: ImageButton get() = required(R.id.btnUndo)
    val btnRedo: ImageButton get() = required(R.id.btnRedo)
    val btnEditorFind: ImageButton get() = required(R.id.btnEditorFind)
    val btnEditorFindReplace: ImageButton get() = required(R.id.btnEditorFindReplace)
    val btnEditorListMode: MaterialButton get() = required(R.id.btnEditorListMode)
    val tvEditorCursorPos: TextView get() = required(R.id.tvEditorCursorPos)
    val textChecklistContainer: LinearLayout get() = required(R.id.textChecklistContainer)
    val rvChecklistItems: androidx.recyclerview.widget.RecyclerView
        get() = required(R.id.rvChecklistItems)
    val btnChecklistAddItem: MaterialButton get() = required(R.id.btnChecklistAddItem)

    // Find & Replace panel
    val textFindReplacePanel: LinearLayout get() = required(R.id.textFindReplacePanel)
    val etFindQuery: EditText get() = required(R.id.etFindQuery)
    val tvFindCounter: TextView get() = required(R.id.tvFindCounter)
    val btnFindPrev: ImageButton get() = required(R.id.btnFindPrev)
    val btnFindNext: ImageButton get() = required(R.id.btnFindNext)
    val btnFindClose: ImageButton get() = required(R.id.btnFindClose)
    val replaceRow: LinearLayout get() = required(R.id.replaceRow)
    val etReplaceQuery: EditText get() = required(R.id.etReplaceQuery)
    val btnReplace: MaterialButton get() = required(R.id.btnReplace)
    val btnReplaceAll: MaterialButton get() = required(R.id.btnReplaceAll)

    val pdfScrollRecyclerView: androidx.recyclerview.widget.RecyclerView
        get() = required(R.id.pdfScrollRecyclerView)
    val pdfControlsLayout: LinearLayout get() = required(R.id.pdfControlsLayout)
    val epubControlsLayout: LinearLayout get() = required(R.id.epubControlsLayout)
    val translationOverlay: CardView get() = required(R.id.translationOverlay)
    val translationOverlayBackground: View get() = required(R.id.translationOverlayBackground)
    val btnCloseTranslation: ImageButton get() = required(R.id.btnCloseTranslation)
    val translationScrollView: ScrollView get() = required(R.id.translationScrollView)
    val tvTranslatedText: TextView get() = required(R.id.tvTranslatedText)
    val translationAttribution: TextView get() = required(R.id.translationAttribution)
    val touchZonesOverlay: LinearLayout get() = required(R.id.touchZonesOverlay)
    val touchZones3Overlay: LinearLayout get() = required(R.id.touchZones3Overlay)
    val touchZonePrevious: View get() = required(R.id.touchZonePrevious)
    val touchZoneNext: View get() = required(R.id.touchZoneNext)
    val touchZone3Previous: View get() = required(R.id.touchZone3Previous)
    val touchZone3Gestures: View get() = required(R.id.touchZone3Gestures)
    val touchZone3Next: View get() = required(R.id.touchZone3Next)
    val touchZonesOverlayNew: View get() = required(R.id.touchZonesOverlayNew)
    val btnDocumentFullscreenExit: ImageButton get() = required(R.id.btnDocumentFullscreenExit)
    val bottomPanelsContainer: LinearLayout get() = required(R.id.bottomPanelsContainer)
    val copyToPanel: LinearLayout get() = required(R.id.copyToPanel)
    val moveToPanel: LinearLayout get() = required(R.id.moveToPanel)
    val copyToPanelHeader: CollapsibleSectionHeader get() = required(R.id.copyToPanelHeader)
    val moveToPanelHeader: CollapsibleSectionHeader get() = required(R.id.moveToPanelHeader)
    val copyToButtonsGrid: GridLayout get() = required(R.id.copyToButtonsGrid)
    val moveToButtonsGrid: GridLayout get() = required(R.id.moveToButtonsGrid)
    val btnTranslationFontDecrease: ImageButton?
        get() = root.findViewById(R.id.btnTranslationFontDecrease)
    val btnTranslationFontIncrease: ImageButton?
        get() = root.findViewById(R.id.btnTranslationFontIncrease)
    val btnSelectTextPdf: TextView?
        get() = root.findViewById(R.id.btnSelectTextPdf)
    val audioTouchZonesOverlay: GridLayout get() = required(R.id.audioTouchZonesOverlay)
    val firstRunHintOverlay: FrameLayout get() = required(R.id.firstRunHintOverlay)
    val ivFirstRunHintDiagram: ImageView? get() = findNullable(R.id.ivFirstRunHintDiagram)
    val tvFirstRunHintText: TextView get() = required(R.id.tvFirstRunHintText)
    val btnDismissFirstRunHint: MaterialButton get() = required(R.id.btnDismissFirstRunHint)
    val playerTransferFeedbackBar: LinearLayout? get() = findNullable(R.id.playerTransferFeedbackBar)
    val tvTransferFeedbackMessage: TextView? get() = findNullable(R.id.tvTransferFeedbackMessage)
    val btnTransferFeedbackOpen: MaterialButton? get() = findNullable(R.id.btnTransferFeedbackOpen)
    val btnTransferFeedbackUndo: MaterialButton? get() = findNullable(R.id.btnTransferFeedbackUndo)
}

private fun <T : View> ActivityPlayerUnifiedBinding.requiredFromRoot(@IdRes id: Int): T {
    return root.findViewById(id) ?: error("Required view not found: id=$id")
}

val ActivityPlayerUnifiedBinding.searchPanel: LinearLayout
    get() = requiredFromRoot(R.id.searchPanel)

val ActivityPlayerUnifiedBinding.etSearchQuery: EditText
    get() = requiredFromRoot(R.id.etSearchQuery)

val ActivityPlayerUnifiedBinding.tvSearchCounter: TextView
    get() = requiredFromRoot(R.id.tvSearchCounter)

val ActivityPlayerUnifiedBinding.btnSearchPrev: ImageButton
    get() = requiredFromRoot(R.id.btnSearchPrev)

val ActivityPlayerUnifiedBinding.btnSearchNext: ImageButton
    get() = requiredFromRoot(R.id.btnSearchNext)

val ActivityPlayerUnifiedBinding.btnCloseSearch: ImageButton
    get() = requiredFromRoot(R.id.btnCloseSearch)

val ActivityPlayerUnifiedBinding.textViewerContainer: FrameLayout
    get() = requiredFromRoot(R.id.textViewerContainer)

val ActivityPlayerUnifiedBinding.btnCloseTextViewer: ImageButton
    get() = requiredFromRoot(R.id.btnCloseTextViewer)

val ActivityPlayerUnifiedBinding.textScrollView: ScrollView
    get() = requiredFromRoot(R.id.textScrollView)

val ActivityPlayerUnifiedBinding.tvTextContent: TextView
    get() = requiredFromRoot(R.id.tvTextContent)

val ActivityPlayerUnifiedBinding.textEditContainer: LinearLayout
    get() = requiredFromRoot(R.id.textEditContainer)

val ActivityPlayerUnifiedBinding.etTextContent: EditText
    get() = requiredFromRoot(R.id.etTextContent)

// S0189: scroll container hosting etTextContent in edit mode
val ActivityPlayerUnifiedBinding.textEditScrollView: ScrollView
    get() = requiredFromRoot(R.id.textEditScrollView)

// S0189: editor action buttons (moved into editorToolbar - see safeViews property docs).
val ActivityPlayerUnifiedBinding.btnEditorSave: ImageButton
    get() = requiredFromRoot(R.id.btnEditorSave)

val ActivityPlayerUnifiedBinding.btnEditorSaveClose: ImageButton
    get() = requiredFromRoot(R.id.btnEditorSaveClose)

val ActivityPlayerUnifiedBinding.btnEditorSaveSend: ImageButton
    get() = requiredFromRoot(R.id.btnEditorSaveSend)

val ActivityPlayerUnifiedBinding.btnEditorSendKeep: ImageButton
    get() = requiredFromRoot(R.id.btnEditorSendKeep)

val ActivityPlayerUnifiedBinding.btnEditorMore: ImageButton
    get() = requiredFromRoot(R.id.btnEditorMore)

val ActivityPlayerUnifiedBinding.btnEditorCancel: ImageButton
    get() = requiredFromRoot(R.id.btnEditorCancel)

val ActivityPlayerUnifiedBinding.textPageNavigation: LinearLayout
    get() = requiredFromRoot(R.id.textPageNavigation)

val ActivityPlayerUnifiedBinding.btnTextPagePrev: ImageButton
    get() = requiredFromRoot(R.id.btnTextPagePrev)

val ActivityPlayerUnifiedBinding.btnTextPageNext: ImageButton
    get() = requiredFromRoot(R.id.btnTextPageNext)

val ActivityPlayerUnifiedBinding.tvTextPageIndicator: TextView
    get() = requiredFromRoot(R.id.tvTextPageIndicator)

val ActivityPlayerUnifiedBinding.tvTextEncodingIndicator: TextView
    get() = requiredFromRoot(R.id.tvTextEncodingIndicator)

// Editor toolbar
val ActivityPlayerUnifiedBinding.editorToolbar: LinearLayout
    get() = requiredFromRoot(R.id.editorToolbar)
val ActivityPlayerUnifiedBinding.btnUndo: ImageButton
    get() = requiredFromRoot(R.id.btnUndo)
val ActivityPlayerUnifiedBinding.btnRedo: ImageButton
    get() = requiredFromRoot(R.id.btnRedo)
val ActivityPlayerUnifiedBinding.btnEditorFind: ImageButton
    get() = requiredFromRoot(R.id.btnEditorFind)
val ActivityPlayerUnifiedBinding.btnEditorFindReplace: ImageButton
    get() = requiredFromRoot(R.id.btnEditorFindReplace)
val ActivityPlayerUnifiedBinding.btnEditorListMode: MaterialButton
    get() = requiredFromRoot(R.id.btnEditorListMode)
val ActivityPlayerUnifiedBinding.tvEditorCursorPos: TextView
    get() = requiredFromRoot(R.id.tvEditorCursorPos)
val ActivityPlayerUnifiedBinding.textChecklistContainer: LinearLayout
    get() = requiredFromRoot(R.id.textChecklistContainer)
val ActivityPlayerUnifiedBinding.rvChecklistItems: androidx.recyclerview.widget.RecyclerView
    get() = requiredFromRoot(R.id.rvChecklistItems)
val ActivityPlayerUnifiedBinding.btnChecklistAddItem: MaterialButton
    get() = requiredFromRoot(R.id.btnChecklistAddItem)

// Find & Replace panel
val ActivityPlayerUnifiedBinding.textFindReplacePanel: LinearLayout
    get() = requiredFromRoot(R.id.textFindReplacePanel)
val ActivityPlayerUnifiedBinding.etFindQuery: EditText
    get() = requiredFromRoot(R.id.etFindQuery)
val ActivityPlayerUnifiedBinding.tvFindCounter: TextView
    get() = requiredFromRoot(R.id.tvFindCounter)
val ActivityPlayerUnifiedBinding.btnFindPrev: ImageButton
    get() = requiredFromRoot(R.id.btnFindPrev)
val ActivityPlayerUnifiedBinding.btnFindNext: ImageButton
    get() = requiredFromRoot(R.id.btnFindNext)
val ActivityPlayerUnifiedBinding.btnFindClose: ImageButton
    get() = requiredFromRoot(R.id.btnFindClose)
val ActivityPlayerUnifiedBinding.replaceRow: LinearLayout
    get() = requiredFromRoot(R.id.replaceRow)
val ActivityPlayerUnifiedBinding.etReplaceQuery: EditText
    get() = requiredFromRoot(R.id.etReplaceQuery)
val ActivityPlayerUnifiedBinding.btnReplace: MaterialButton
    get() = requiredFromRoot(R.id.btnReplace)
val ActivityPlayerUnifiedBinding.btnReplaceAll: MaterialButton
    get() = requiredFromRoot(R.id.btnReplaceAll)

val ActivityPlayerUnifiedBinding.pdfControlsLayout: LinearLayout
    get() = requiredFromRoot(R.id.pdfControlsLayout)

val ActivityPlayerUnifiedBinding.btnPdfPrevPage: ImageButton
    get() = requiredFromRoot(R.id.btnPdfPrevPage)

val ActivityPlayerUnifiedBinding.btnPdfHome: View
    get() = requiredFromRoot(R.id.btnPdfHome)

val ActivityPlayerUnifiedBinding.btnPdfZoomOut: ImageButton
    get() = requiredFromRoot(R.id.btnPdfZoomOut)

val ActivityPlayerUnifiedBinding.tvPdfPageIndicator: TextView?
    get() = root.findViewById(R.id.tvPdfPageIndicator)

val ActivityPlayerUnifiedBinding.btnPdfZoomIn: ImageButton
    get() = requiredFromRoot(R.id.btnPdfZoomIn)

val ActivityPlayerUnifiedBinding.btnPdfNextPage: ImageButton
    get() = requiredFromRoot(R.id.btnPdfNextPage)

val ActivityPlayerUnifiedBinding.btnPdfEnd: ImageButton?
    get() = root.findViewById(R.id.btnPdfEnd)

val ActivityPlayerUnifiedBinding.btnTranslatePdf: ImageButton?
    get() = root.findViewById(R.id.btnTranslatePdf)

val ActivityPlayerUnifiedBinding.btnTranslationFontDecrease: ImageButton?
    get() = root.findViewById(R.id.btnTranslationFontDecrease)

val ActivityPlayerUnifiedBinding.btnTranslationFontIncrease: ImageButton?
    get() = root.findViewById(R.id.btnTranslationFontIncrease)

val ActivityPlayerUnifiedBinding.btnGoogleLensPdf: ImageButton?
    get() = root.findViewById(R.id.btnGoogleLensPdf)

val ActivityPlayerUnifiedBinding.btnSearchPdf: ImageButton?
    get() = root.findViewById(R.id.btnSearchPdf)

val ActivityPlayerUnifiedBinding.epubControlsLayout: LinearLayout
    get() = requiredFromRoot(R.id.epubControlsLayout)

val ActivityPlayerUnifiedBinding.btnEpubPrevChapter: ImageButton
    get() = requiredFromRoot(R.id.btnEpubPrevChapter)

val ActivityPlayerUnifiedBinding.btnEpubHome: View
    get() = requiredFromRoot(R.id.btnEpubHome)

val ActivityPlayerUnifiedBinding.tvEpubChapterIndicator: TextView
    get() = requiredFromRoot(R.id.tvEpubChapterIndicator)

val ActivityPlayerUnifiedBinding.btnEpubToc: ImageButton
    get() = requiredFromRoot(R.id.btnEpubToc)

val ActivityPlayerUnifiedBinding.btnEpubFontSizeDecrease: ImageButton
    get() = requiredFromRoot(R.id.btnEpubFontSizeDecrease)

val ActivityPlayerUnifiedBinding.btnEpubFontSizeIncrease: ImageButton
    get() = requiredFromRoot(R.id.btnEpubFontSizeIncrease)

val ActivityPlayerUnifiedBinding.btnEpubNextChapter: ImageButton
    get() = requiredFromRoot(R.id.btnEpubNextChapter)

val ActivityPlayerUnifiedBinding.translationOverlay: CardView
    get() = requiredFromRoot(R.id.translationOverlay)

val ActivityPlayerUnifiedBinding.translationOverlayBackground: View
    get() = requiredFromRoot(R.id.translationOverlayBackground)

val ActivityPlayerUnifiedBinding.btnCloseTranslation: ImageButton
    get() = requiredFromRoot(R.id.btnCloseTranslation)

val ActivityPlayerUnifiedBinding.translationScrollView: ScrollView
    get() = requiredFromRoot(R.id.translationScrollView)

val ActivityPlayerUnifiedBinding.tvTranslatedText: TextView
    get() = requiredFromRoot(R.id.tvTranslatedText)
