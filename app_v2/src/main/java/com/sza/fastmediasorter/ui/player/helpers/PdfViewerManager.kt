package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.MotionEvent
import android.view.View
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.domain.stats.ViewKind
import com.sza.fastmediasorter.ui.player.views.ZoomablePageListView
import com.sza.fastmediasorter.util.showBoundToHost
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import kotlin.math.abs

/** PlayerActivity PDF viewer: PdfRenderer pages (2x screen res), prev/next navigation, lifecycle, OCR translation, last-page restore. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@android.annotation.SuppressLint("SetTextI18n")
class PdfViewerManager(
    // S0380: decoupled from ActivityPlayerUnifiedBinding to a layout root so the PDF viewer drives
    // both the full unified player layout and the trimmed document standalone layout.
    root: View,
    private val networkFileManager: NetworkFileManager,
    private val settingsRepository: SettingsRepository,
    private val coroutineScope: CoroutineScope,
    private val callback: PdfViewerCallback,
    private val translationManager: TranslationManager,
    private val playbackPositionRepository: com.sza.fastmediasorter.domain.repository.PlaybackPositionRepository,
    // S0473: usage-statistics sink. Fire-and-forget; no-ops when collection is disabled.
    private val statsSink: StatsSink,
    // The one IO seam of this viewer: a host holding the @IoDispatcher binding or a test passes its own.
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BaseDocumentViewerManager(root) {
    private val safeViews = PlayerBindingSafeViews(root)

    interface PdfViewerCallback {
        fun showError(message: String)
        fun onEnterFullscreenMode()
        fun onExitFullscreenMode()
        fun displayOcrText(text: String)
        fun shareFileToGoogleLens(file: File)
        fun isLandscapeMode(): Boolean
    }

    // PDF Renderer state
    private var pdfRenderer: PdfRenderer? = null
    private var currentPdfPage: PdfRenderer.Page? = null
    private var pdfParcelFileDescriptor: ParcelFileDescriptor? = null
    private var currentPdfPageIndex = 0
    var pdfPageCount = 0
    private var currentPdfFile: File? = null
    private var currentPdfPath: String? = null // Original file path for position saving

    // Translation state
    private var translationEnabled = false
    private var currentPageBitmap: Bitmap? = null

    fun getCurrentPageBitmap(): Bitmap? = currentPageBitmap

    private var isTranslationExpanded = false
    private var isLensStyleEnabled = false // Google Lens style mode
    private val translationCoordinator by lazy {
        PdfTranslationCoordinator(
            root = root,
            safeViews = safeViews,
            coroutineScope = coroutineScope,
            settingsRepository = settingsRepository,
            translationManager = translationManager,
            getCurrentPageBitmap = { currentPageBitmap },
            getCurrentPdfFile = { currentPdfFile },
            getCurrentPdfPageIndex = { currentPdfPageIndex },
            setIsLensStyleEnabled = { isLensStyleEnabled = it },
            onError = callback::showError,
            onSimpleTextTranslated = ::showTranslationCard,
        )
    }
    // Note: Translation cache moved to global TranslationCacheManager singleton

    // Fullscreen mode state
    private var isFullscreenMode = false

    // Scroll mode state
    private var isScrollMode = false
    private var pdfPageAdapter: PdfPageAdapter? = null
    private var bitmapCache: PdfBitmapCache? = null
    private var rendererWrapper: PdfRendererWrapper? = null

    // Color mode state (night/sepia)
    private var currentColorMode = PdfColorConversion.PdfColorMode.NORMAL

    // Page render job for cancellation on rapid navigation (C2 fix)
    private var pageRenderJob: Job? = null

    private val carriedPageMatrix = Matrix()
    private var hasCarriedPageMatrix = false

    // S1355: every setImageBitmap makes PhotoView run resetMatrix(), which fires the matrix-change
    // listener with an identity supplementary matrix. That listener keeps the carry live for rotation,
    // so without this guard a page turn would overwrite the carry between the capture and the restore
    // a few lines later and the S1327 transfer would silently die.
    private var isSwappingPageBitmap = false

    // S1355: all three hosts declare configChanges="orientation|screenSize|..", so rotation keeps the
    // activity alive and only hands PhotoView a new frame - setFrame runs attacher.update(), which ends
    // in resetMatrix() and drops the zoom. View.layout() runs setFrame before its layout-change
    // listeners, so this is the first point at which the new base matrix exists and the carry can be
    // re-applied. Subscribing on the manager's own view covers PlayerActivity,
    // DocumentStandaloneActivity and StandaloneViewManager without editing any of them.
    // Held as a field, not an anonymous lambda: the PhotoView belongs to the host layout and outlives
    // this manager, so close() has to unregister it or the manager and its bitmaps stay reachable.
    private val rotationCarryLayoutListener =
        View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val sizeChanged =
                (right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)
            val photoView = safeViews.photoView
            val canRestore = hasCarriedPageMatrix &&
                photoView.drawable != null &&
                photoView.width > 0 &&
                photoView.height > 0
            if (sizeChanged && canRestore) {
                isSwappingPageBitmap = true
                try {
                    photoView.setSuppMatrix(carriedPageMatrix)
                } finally {
                    isSwappingPageBitmap = false
                }
                // Re-read the applied matrix: setDisplayMatrix clamps it to the new frame through
                // checkMatrixBounds, so the stored carry must be the effective one, not the request.
                photoView.getSuppMatrix(carriedPageMatrix)
            }
        }

    // S0196 Phase 04: one-shot tag emitted when the first PDF page bitmap is pushed to
    // the PhotoView - "primary content rendered" for the StandalonePlayer docs branch.
    private var firstPageRenderedLogged = false

    // Single-thread dispatcher for PdfRenderer (non-thread-safe API)
    private val pdfDispatcher = ioDispatcher.limitedParallelism(1)

    // Text selection mode overlay manager
    private val pdfTextSelectionManager = PdfTextSelectionManager(
        root = root,
        safeViews = safeViews,
        settingsRepository = settingsRepository,
        coroutineScope = coroutineScope,
        translationManager = translationManager,
        pdfDispatcher = pdfDispatcher,
        onTranslateResult = { showTranslationCard(it) },
        onError = { callback.showError(it) },
        onReadAloud = { text -> speakText(text) }
    )

    // TTS delegate for "Read Aloud" feature
    private val pdfTtsDelegate = PdfTtsDelegate(
        context = root.context,
        coroutineScope = coroutineScope,
        pdfTextSelectionManager = pdfTextSelectionManager
    )

    // Delegate for link detection, tap-to-open, search, OCR text copy, and Google Lens sharing
    private val pdfLinkAndSearchManager = PdfLinkAndSearchManager(
        root = root,
        safeViews = safeViews,
        settingsRepository = settingsRepository,
        coroutineScope = coroutineScope,
        translationManager = translationManager,
        getCurrentPageIndex = { currentPdfPageIndex },
        onError = { callback.showError(it) },
        onShareToGoogleLens = { file -> callback.shareFileToGoogleLens(file) }
    )

    // The page asked for last: [currentPdfPageIndex] follows only once its render is on screen.
    private var requestedPageIndex = 0

    private val findHost = object : PdfFindHost {
        override val pageCount get() = pdfPageCount
        override val documentPath get() = currentPdfPath
        override val isScrollMode get() = isInScrollMode()
        override val requestedPage get() = if (isInScrollMode()) currentPdfPageIndex else requestedPageIndex
        override val renderedPage get() = currentPdfPageIndex

        override fun turnToPage(pageIndex: Int) {
            stopTtsOnPageChange()
            showPdfPage(pageIndex)
        }

        override fun scrollToPage(pageIndex: Int) = scrollToPdfPage(pageIndex)

        override suspend fun nativeMarks(pageIndex: Int, query: String): List<List<PdfMarkBox>> {
            val wrapper = rendererWrapper
            return if (Build.VERSION.SDK_INT >= PdfNativeTextLayout.API_NATIVE_PDF_TEXT && wrapper != null) {
                withContext(pdfDispatcher) { wrapper.findNativeMarks(pageIndex, query) }
            } else {
                emptyList()
            }
        }

        override fun reportTextlessDocument() =
            callback.showError(root.context.getString(R.string.pdf_search_document_no_text))
    }

    /** Find in the open document; the search panel drives it directly. */
    internal val findManager = PdfFindManager(
        safeViews = safeViews,
        textSource = rendererPageTextSource(
            scope = coroutineScope,
            wrapper = { rendererWrapper },
            renderDispatcher = pdfDispatcher,
            settingsRepository = settingsRepository,
            translationManager = translationManager,
        ),
        host = findHost,
    )

    init {
        bindPageViewListeners()
        bindOverlayListeners()
    }

    private fun bindPageViewListeners() {
        // S0949: widen the shared PDF PhotoView zoom range to 0.3x..10x so both the in-app player and
        // the document standalone host expose the same swipe/pinch/button band (default was 1x..3x).
        safeViews.photoView.setScaleLevels(PDF_MIN_SCALE, PDF_MEDIUM_SCALE, PDF_MAX_SCALE)

        // Listen for scale/position changes on PhotoView to update translation overlay
        safeViews.photoView.setOnMatrixChangeListener {
            // S1355: rotation never reaches showPdfPage, and resetMatrix() has already run by the time
            // any callback lands, so there is no "before" moment left to snapshot. Keeping the carry
            // current on every zoom/pan is what leaves something to restore after the new frame.
            if (!isSwappingPageBitmap && safeViews.photoView.drawable != null) {
                safeViews.photoView.getSuppMatrix(carriedPageMatrix)
                hasCarriedPageMatrix = true
            }

            // Update translation overlay position when PDF is zoomed/panned
            if (safeViews.translationLensOverlay.isVisible == true && currentPageBitmap != null) {
                val viewWidth = safeViews.photoView.width
                val viewHeight = safeViews.photoView.height
                val bitmapWidth = currentPageBitmap?.width ?: 1
                val bitmapHeight = currentPageBitmap?.height ?: 1

                safeViews.translationLensOverlay.setScale(
                    bitmapWidth,
                    bitmapHeight,
                    viewWidth,
                    viewHeight
                )
            }
        }

        safeViews.photoView.addOnLayoutChangeListener(rotationCarryLayoutListener)
    }

    private fun bindOverlayListeners() {
        // Setup translation overlay click to expand/collapse
        safeViews.translationOverlay.setOnClickListener {
            toggleTranslationOverlaySize()
        }

        // Setup close button for translation overlay (simple mode)
        safeViews.btnCloseTranslation.setOnClickListener {
            safeViews.translationOverlay.isVisible = false
            if (isTranslationExpanded) {
                toggleTranslationOverlaySize()
            }
        }

        // Setup exit from fullscreen mode
        safeViews.pdfFullscreenOverlay?.setOnClickListener {
            exitFullscreenMode()
        }
        safeViews.pdfFullscreenPhotoView?.setOnClickListener {
            exitFullscreenMode()
        }
        safeViews.btnExitPdfFullscreen?.setOnClickListener {
            exitFullscreenMode()
        }

        // Setup page indicator click to show "Go to page" dialog
        safeViews.tvPdfPageIndicatorOrNull?.setOnClickListener {
            if (pdfPageCount > 1) {
                showGoToPageDialog()
            }
        }

        // Text selection mode button: toggle overlay with selectable page text
        safeViews.btnSelectTextPdf?.setOnClickListener {
            openPdfTextSelection()
        }
    }

    /** Toggle translation overlay between compact and fullscreen modes */
    private fun toggleTranslationOverlaySize() {
        isTranslationExpanded = !isTranslationExpanded

        val layoutParams = safeViews.translationOverlay.layoutParams as? android.widget.FrameLayout.LayoutParams ?: return
        val scrollViewLayoutParams = safeViews.translationScrollView.layoutParams as? android.widget.LinearLayout.LayoutParams ?: return

        if (isTranslationExpanded) {
            // Fullscreen mode: match_parent height, no margin, opaque background
            layoutParams.width = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            layoutParams.height = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            layoutParams.setMargins(0, 0, 0, 0)
            layoutParams.gravity = android.view.Gravity.NO_GRAVITY

            scrollViewLayoutParams.height = android.widget.LinearLayout.LayoutParams.MATCH_PARENT
            scrollViewLayoutParams.setMargins(0, 0, 0, 0)

            safeViews.translationOverlay.setCardBackgroundColor(
                android.graphics.Color.parseColor("#FF000000")
            ) // Opaque black
        } else {
            // Compact mode: wrap_content with maxHeight=300dp, margin, semi-transparent
            layoutParams.width = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            layoutParams.height = android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            val margin = (8 * root.context.resources.displayMetrics.density).toInt()
            layoutParams.setMargins(margin, margin, margin, margin)
            layoutParams.gravity = android.view.Gravity.TOP or android.view.Gravity.START

            // Use 40% of screen height for compact mode (adapts to all screen sizes)
            val screenHeight = root.context.resources.displayMetrics.heightPixels
            val maxHeightPx = (screenHeight * 0.4f).toInt()
            scrollViewLayoutParams.height = maxHeightPx
            scrollViewLayoutParams.setMargins(0, 0, 0, 0)

            safeViews.translationOverlay.setCardBackgroundColor(
                android.graphics.Color.parseColor("#B0000000")
            ) // Semi-transparent
        }

        safeViews.translationOverlay.layoutParams = layoutParams
        safeViews.translationScrollView.layoutParams = scrollViewLayoutParams
    }

    /** Show dialog to jump to specific PDF page */
    private fun showGoToPageDialog() {
        val context = root.context
        val editText = android.widget.EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = context.getString(com.sza.fastmediasorter.R.string.goto_page_hint, pdfPageCount)
            setText("${currentPdfPageIndex + 1}")
            selectAll()
        }

        com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
            .setTitle(com.sza.fastmediasorter.R.string.goto_page_title)
            .setMessage(com.sza.fastmediasorter.R.string.goto_page_message)
            .setView(editText)
            .setPositiveButton(com.sza.fastmediasorter.R.string.goto_page_button) { dialog, _ ->
                val pageNumber = editText.text.toString().toIntOrNull()
                if (pageNumber != null && pageNumber in 1..pdfPageCount) {
                    stopTtsOnPageChange()
                    showPdfPage(pageNumber - 1) // Convert to 0-based index
                } else {
                    callback.showError(
                        context.getString(com.sza.fastmediasorter.R.string.invalid_page_number, pdfPageCount)
                    )
                }
                dialog.dismiss()
            }
            .setNegativeButton(com.sza.fastmediasorter.R.string.cancel) { dialog, _ ->
                dialog.dismiss()
            }
            .showBoundToHost(context)
    }

    /** Display PDF file in PhotoView (reused for PDF pages) */
    fun displayPdf(mediaFile: MediaFile) {
        safeViews.imageView.isVisible = false
        safeViews.photoDualSurfaceContainerOrNull?.isVisible = true
        safeViews.photoView.isVisible = true // Reuse PhotoView for PDF pages.
        safeViews.playerView.isVisible = false
        safeViews.epubWebView.isVisible = false
        safeViews.epubControlsLayout.isVisible = false
        safeViews.audioCoverArtView.isVisible = false
        safeViews.audioInfoOverlay.isVisible = false
        // S0380: text-viewer and the deprecated image-translate button are cross-type views the
        // trimmed document-standalone layout omits (it never shows text/image). Reset by presence so
        // PdfViewerManager works on both the full unified layout and the trimmed standalone one.
        safeViews.setVisibleIfPresent(R.id.textViewerContainer, false)
        safeViews.setVisibleIfPresent(R.id.btnTranslateImage, false)
        safeViews.pdfControlsLayout.isVisible = true
        safeViews.playerProgressBar.isVisible = true
        // btnCopyTextCmd is re-shown by CommandPanelController in landscape; routes to copyPageTextToClipboard().
        safeViews.btnCopyTextCmd.isVisible = false
        safeViews.btnCopyTextCmd.setOnClickListener { copyPageTextToClipboard() }
        safeViews.btnEditTextCmd.isVisible = false
        safeViews.btnTranslateTextCmd.isVisible = false
        safeViews.btnSearchTextCmd.isVisible = false
        safeViews.btnSearchEpubCmd.isVisible = false
        safeViews.btnTranslateEpubCmd.isVisible = false
        // S3776: a document switch must stop the previous document's page-render job before its
        // renderer is retired.
        pageRenderJob?.cancel()
        pageRenderJob = null
        // Re-showing the same document keeps the reading going; a switch must not speak the old one.
        if (currentPdfPath != mediaFile.path) stopTtsOnPageChange()
        closePdfRenderer()
        // S1327: closePdfRenderer leaves the PhotoView image in place, so the next document's first page
        // would capture the previous document's zoom off the stale drawable and re-apply it. Dropping the
        // image with the carry is what makes the reset survive into the first render.
        safeViews.photoView.setImageBitmap(null)
        carriedPageMatrix.reset()
        hasCarriedPageMatrix = false
        pdfLinkAndSearchManager.clearDocumentState()
        findManager.onDocumentChanged()
        // Translation cache is intentionally NOT cleared - preserves translations when switching files.
        val isNetworkFile = mediaFile.path.startsWith("smb://") || mediaFile.path.startsWith("sftp://") || mediaFile.path.startsWith("ftp://") || mediaFile.path.startsWith("https://")
        val loadingToastJob = coroutineScope.launch(Dispatchers.Main) {
            // Immediate toast for network (always slow), 2s delay for local.
            kotlinx.coroutines.delay(if (isNetworkFile) 0 else 2000)
            if (safeViews.playerProgressBar.isVisible) {
                android.widget.Toast.makeText(
                    root.context,
                    root.context.getString(com.sza.fastmediasorter.R.string.please_wait),
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }

        coroutineScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(50) // Let UI render the ProgressBar before heavy IO.
            val settings = withContext(ioDispatcher) { settingsRepository.getSettings().first() }
            // PDF cmd buttons: landscape + feature flag; portrait routes via overflow menu.
            val isLandscape = callback.isLandscapeMode()
            safeViews.btnTranslatePdfCmd.isVisible = isLandscape && settings.enableTranslation
            // Lens is ALWAYS_OFF by default (ShareTargetDefault); visible only when user explicitly opted in.
            safeViews.btnGoogleLensPdfCmd.isVisible = isLandscape && "lens" in settings.enabledShareTargets
            safeViews.btnOcrPdfCmd.isVisible = isLandscape && settings.enableOcr
            safeViews.btnSearchPdfCmd.isVisible = isLandscape
            safeViews.btnSelectTextPdf?.isVisible = true // OCR (API<35) or native (API35+).

            try {
                val startTime = System.currentTimeMillis()
                val file = withContext(ioDispatcher) {
                    try {
                        networkFileManager.prepareFileForRead(mediaFile)
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        withContext(Dispatchers.Main) {
                            loadingToastJob.cancel()
                            safeViews.playerProgressBar.isVisible = false
                            callback.showError(root.context.getString(R.string.pdf_load_failed))
                        }
                        throw e
                    }
                }

                if (!withContext(ioDispatcher) { file.exists() }) {
                    loadingToastJob.cancel()
                    safeViews.playerProgressBar.isVisible = false
                    callback.showError(root.context.getString(R.string.pdf_file_not_found))
                    return@launch
                }

                withContext(ioDispatcher) {
                    try {
                        pdfParcelFileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                        pdfRenderer = PdfRenderer(pdfParcelFileDescriptor!!)
                        pdfPageCount = pdfRenderer?.pageCount ?: 0
                        currentPdfPageIndex = 0
                        currentPdfFile = file
                        currentPdfPath = mediaFile.path // Store original path for position saving
                        // S0473: one document opened; pages carries the loaded page count. Emitted
                        // once on successful open, not per page render.
                        statsSink.record(StatsEvent.View(ViewKind.DOCUMENT, pages = pdfPageCount.toLong()))

                        // Create thread-safe wrapper and cache for scroll mode
                        rendererWrapper = PdfRendererWrapper(pdfRenderer!!)
                        bitmapCache = PdfBitmapCache()
                        isScrollMode = settings.pdfScrollMode
                        currentColorMode = PdfColorConversion.fromName(settings.pdfColorMode)

                        // Restore last viewed page position
                        val savedPage = playbackPositionRepository.getPosition(mediaFile.path)
                        val startPage = if (savedPage != null && savedPage > 0 && savedPage < pdfPageCount) {
                            savedPage.toInt()
                        } else {
                            0
                        }

                        withContext(Dispatchers.Main) {
                            loadingToastJob.cancel()
                            if (pdfPageCount > 0) {
                                if (isScrollMode) {
                                    setupScrollMode(startPage)
                                } else {
                                    setupPageMode(startPage)
                                }

                                // Force command panel button visibility update after page is rendered
                                // Only show in landscape mode; portrait uses overflow menu
                                val isLandscapePostRender = callback.isLandscapeMode()
                                safeViews.btnTranslatePdfCmd.isVisible = isLandscapePostRender && settings.enableTranslation
                                safeViews.btnGoogleLensPdfCmd.isVisible = isLandscapePostRender && "lens" in settings.enabledShareTargets
                                safeViews.btnOcrPdfCmd.isVisible = isLandscapePostRender && settings.enableOcr
                                safeViews.btnSearchPdfCmd.isVisible = isLandscapePostRender

                                // Hide navigation controls for single-page PDFs
                                val isSinglePage = pdfPageCount == 1
                                safeViews.btnPdfPrevPage.isVisible = !isSinglePage
                                safeViews.btnPdfNextPage.isVisible = !isSinglePage
                                safeViews.tvPdfPageIndicatorOrNull?.isVisible = !isSinglePage
                                PdfLinkSupportNotice.showOnce(root.context)
                            } else {
                                safeViews.tvPdfPageIndicatorOrNull?.text = root.context.getString(R.string.pdf_empty)
                            }
                        }
                    } catch (e: SecurityException) {
                        Timber.w(e, "Protected PDF cannot be opened by the platform renderer")
                        withContext(Dispatchers.Main) {
                            loadingToastJob.cancel()
                            safeViews.playerProgressBar.isVisible = false
                            callback.showError(root.context.getString(R.string.protected_file_unsupported))
                        }
                    } catch (e: Exception) {
                        e.errorUnlessCancellation("Error initializing PDF renderer")
                        withContext(Dispatchers.Main) {
                            loadingToastJob.cancel()
                            safeViews.playerProgressBar.isVisible = false
                            callback.showError(root.context.getString(R.string.pdf_read_failed))
                        }
                    }
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("Error loading PDF")
                loadingToastJob.cancel()
                safeViews.playerProgressBar.isVisible = false
                callback.showError(root.context.getString(R.string.pdf_display_error))
            }
        }
    }

    /** Navigate to previous PDF page */
    fun showPreviousPage() {
        if (currentPdfPageIndex > 0) {
            // Clear translation overlays before page change
            clearTranslationOverlays()
            stopTtsOnPageChange()
            showPdfPage(currentPdfPageIndex - 1)

            // Re-translate new page if translation was enabled
            if (translationEnabled) {
                coroutineScope.launch {
                    delay(500) // Wait for PDF page to render
                    translateCurrentPage()
                }
            }
        }
    }

    /** Navigate to next PDF page */
    fun showNextPage() {
        if (currentPdfPageIndex < pdfPageCount - 1) {
            // Clear translation overlays before page change
            clearTranslationOverlays()
            stopTtsOnPageChange()
            showPdfPage(currentPdfPageIndex + 1)

            // Re-translate new page if translation was enabled
            if (translationEnabled) {
                coroutineScope.launch {
                    delay(500) // Wait for PDF page to render
                    translateCurrentPage()
                }
            }
        }
    }

    /**
     * Navigate to first PDF page (To begin). Scroll mode moves the list: the page-mode render path
     * draws into the PhotoView, which scroll mode keeps hidden.
     */
    fun showFirstPage() {
        if (isScrollMode) {
            if (pdfRenderer != null && pdfPageCount > 0) scrollToPdfPage(0)
            return
        }
        if (currentPdfPageIndex > 0) {
            // Clear translation overlays before page change
            clearTranslationOverlays()
            stopTtsOnPageChange()
            showPdfPage(0)

            // Re-translate new page if translation was enabled
            if (translationEnabled) {
                coroutineScope.launch {
                    delay(500) // Wait for PDF page to render
                    translateCurrentPage()
                }
            }
        }
    }

    /** Navigate to last PDF page (To end); same scroll-mode rule as [showFirstPage]. */
    fun showLastPage() {
        if (pdfRenderer == null || pdfPageCount == 0) return
        val lastIndex = pdfPageCount - 1
        if (isScrollMode) {
            scrollToPdfPage(lastIndex)
            return
        }
        if (currentPdfPageIndex < lastIndex) {
            clearTranslationOverlays()
            stopTtsOnPageChange()
            showPdfPage(lastIndex)

            if (translationEnabled) {
                coroutineScope.launch {
                    delay(500) // Wait for PDF page to render
                    translateCurrentPage()
                }
            }
        }
    }

    // ========== Scroll Mode ==========

    /** Setup page mode (single-page PhotoView with fling navigation). This is the legacy/default mode. */
    private fun setupPageMode(startPage: Int) {
        safeViews.photoDualSurfaceContainerOrNull?.isVisible = true
        safeViews.photoView.isVisible = true
        safeViews.pdfScrollRecyclerView.isVisible = false
        safeViews.btnPdfPrevPage.isVisible = pdfPageCount > 1
        safeViews.btnPdfNextPage.isVisible = pdfPageCount > 1
        safeViews.playerProgressBar.isVisible = true
        showPdfPage(startPage)
    }

    /** Setup scroll mode (vertical RecyclerView with all pages). Uses PdfPageAdapter with PdfRendererWrapper for thread-safe rendering. */
    private fun setupScrollMode(startPage: Int) {
        safeViews.photoDualSurfaceContainerOrNull?.isVisible = false
        safeViews.photoView.isVisible = false
        safeViews.pdfScrollRecyclerView.isVisible = true
        safeViews.playerProgressBar.isVisible = false
        safeViews.btnPdfPrevPage.isVisible = false
        safeViews.btnPdfNextPage.isVisible = false
        val wrapper = rendererWrapper ?: return
        val cache = bitmapCache ?: return
        val displayWidth = root.resources.displayMetrics.widthPixels
        val adapter = PdfPageAdapter(
            rendererWrapper = wrapper,
            bitmapCache = cache,
            coroutineScope = coroutineScope,
            renderWidth = displayWidth,
            pageViewListener = findManager,
        ).also { it.setColorFilter(PdfColorConversion.getColorFilter(currentColorMode)) }
        pdfPageAdapter = adapter
        (safeViews.pdfScrollRecyclerView as? ZoomablePageListView)?.apply {
            resetZoom()
            // Pages render at display width; past 1.5x they would visibly soften, so re-render wider.
            // PdfRendererWrapper caps either side at its max dimension, which bounds the memory.
            setOnZoomSettledListener { zoom ->
                val factor = if (zoom > SCROLL_RERENDER_ZOOM) SCROLL_RENDER_FACTOR else 1
                pdfPageAdapter?.setRenderWidth(displayWidth * factor)
            }
        }
        val layoutManager = LinearLayoutManager(root.context, LinearLayoutManager.VERTICAL, false)
        safeViews.pdfScrollRecyclerView.layoutManager = layoutManager
        safeViews.pdfScrollRecyclerView.adapter = adapter
        safeViews.pdfScrollRecyclerView.clearOnScrollListeners() // M5 fix: prevent accumulation.
        safeViews.pdfScrollRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val firstVisible = layoutManager.findFirstCompletelyVisibleItemPosition()
                val visiblePage = if (firstVisible >= 0) firstVisible else layoutManager.findFirstVisibleItemPosition()
                if (visiblePage >= 0 && visiblePage != currentPdfPageIndex) {
                    stopTtsOnPageChange()
                    currentPdfPageIndex = visiblePage
                    safeViews.tvPdfPageIndicatorOrNull?.text = "${visiblePage + 1} / $pdfPageCount"
                    saveCurrentPagePosition()
                }
            }
        })
        if (startPage > 0) layoutManager.scrollToPositionWithOffset(startPage, 0)
        currentPdfPageIndex = startPage
        safeViews.tvPdfPageIndicatorOrNull?.text = "${startPage + 1} / $pdfPageCount"
        safeViews.tvPdfPageIndicatorOrNull?.isVisible = pdfPageCount > 1
    }

    /** Toggle between page mode and scroll mode. Persists preference to settings. */
    fun toggleScrollMode() {
        isScrollMode = !isScrollMode

        // S1355: switching page/scroll mode is a deliberate reframing, not a rotation - carrying the
        // zoom across it would restore a matrix into a view the user asked to see afresh.
        carriedPageMatrix.reset()
        hasCarriedPageMatrix = false
        findManager.onViewsReplaced()

        // Persist preference
        coroutineScope.launch(ioDispatcher) {
            try {
                settingsRepository.updateSettings { it.copy(pdfScrollMode = isScrollMode) }
            } catch (e: Exception) {
                e.errorUnlessCancellation("PDF: Failed to persist scroll mode preference")
            }
        }

        // Clean up current adapter if switching away from scroll mode
        if (!isScrollMode) {
            pdfPageAdapter?.invalidateCache()
            pdfPageAdapter = null
            safeViews.pdfScrollRecyclerView.adapter = null
            setupPageMode(currentPdfPageIndex)
        } else {
            // Close current page before switching (PdfRenderer requires it)
            currentPdfPage?.close()
            currentPdfPage = null
            safeViews.photoView.setImageBitmap(null)
            currentPageBitmap = null
            bitmapCache?.clear()
            setupScrollMode(currentPdfPageIndex)
        }
    }

    /** Check if currently in scroll mode. */
    fun isInScrollMode(): Boolean = isScrollMode

    /** Toggle PDF color mode: NORMAL → NIGHT → SEPIA → NORMAL. Applies ColorMatrixColorFilter to both page mode (PhotoView) and scroll mode (adapter). Persists preference to settings. */
    fun toggleColorMode() {
        currentColorMode = PdfColorConversion.nextMode(currentColorMode)
        val filter = PdfColorConversion.getColorFilter(currentColorMode)

        // Apply to PhotoView (page mode)
        safeViews.photoView.colorFilter = filter

        // Apply to adapter (scroll mode)
        pdfPageAdapter?.setColorFilter(filter)

        // Persist preference
        coroutineScope.launch(ioDispatcher) {
            try {
                settingsRepository.updateSettings { it.copy(pdfColorMode = currentColorMode.name) }
            } catch (e: Exception) {
                e.errorUnlessCancellation("PDF: Failed to persist color mode preference")
            }
        }
    }

    /** Show thumbnail navigation BottomSheet. Displays a grid of low-res page thumbnails for quick page jumping. */
    fun showThumbnailNavigation() = PdfThumbnailSheet.show(
        root = root,
        safeViews = safeViews,
        rendererWrapper = rendererWrapper,
        pdfPageCount = pdfPageCount,
        currentPdfPageIndex = currentPdfPageIndex,
        coroutineScope = coroutineScope,
        isScrollMode = isScrollMode,
        onPageScrollSelected = ::scrollToPdfPage,
        onPagePicked = { page ->
            stopTtsOnPageChange()
            showPdfPage(page)
        },
    )

    private fun scrollToPdfPage(page: Int) {
        stopTtsOnPageChange()
        val layoutManager = safeViews.pdfScrollRecyclerView.layoutManager as? LinearLayoutManager
        layoutManager?.scrollToPositionWithOffset(page, 0)
        currentPdfPageIndex = page
        safeViews.tvPdfPageIndicatorOrNull?.text = "${page + 1} / $pdfPageCount"
        saveCurrentPagePosition()
    }

    /** Toggle translation on/off for current PDF page */
    fun toggleTranslation() {
        translationEnabled = !translationEnabled

        if (translationEnabled) {
            // Translate current page
            translateCurrentPage()
        } else {
            // Clear and hide all translation overlays
            clearTranslationOverlays()
            if (isTranslationExpanded) {
                toggleTranslationOverlaySize()
            }
        }

        // Use alpha instead of imageTintList: tinting with a solid colour destroys
        // the LanguageBadgeDrawable text, making the badge appear as a solid block.
        safeViews.btnTranslatePdfCmd.alpha = if (translationEnabled) 1.0f else 0.55f
    }

    /** Force enable translation and translate current page. Used when settings are changed via long-press dialog. */
    fun forceTranslate() {
        translationEnabled = true
        translateCurrentPage()

        // Update command panel button alpha to indicate active translation
        safeViews.btnTranslatePdfCmd.alpha = 1.0f
    }

    /** Extract text from current PDF page using OCR (no translation). Shows recognized text in overlay for user to copy. */
    fun extractTextFromCurrentPage() {
        pdfLinkAndSearchManager.extractTextFromCurrentPage(
            currentBitmap = currentPageBitmap,
            onOcrResult = { callback.displayOcrText(it) }
        )
    }

    /** OCR current PDF page and copy extracted text to clipboard. Does not switch views - stays on the PDF page. */
    fun copyPageTextToClipboard() {
        pdfLinkAndSearchManager.copyPageTextToClipboard(currentPageBitmap)
    }

    /** OCR + ML Kit translation of the current page (overlay or Lens style). Delegated to [PdfTranslationCoordinator]. */
    private fun translateCurrentPage() = translationCoordinator.translateCurrentPage()

    // ── TTS Read Aloud ─────────────────────────────────────────────────────────

    /** Toggle TTS for the current PDF page. Extracts page text (native API 35+ or OCR fallback), then speaks it. */
    fun toggleReadAloud() {
        pdfTtsDelegate.toggle(currentPdfPageIndex, currentPageBitmap, pdfRenderer)
    }

    /** Speak arbitrary [text] aloud - used by the text-selection floating ActionMode callback. */
    fun speakText(text: String) {
        pdfTtsDelegate.speakText(text)
    }

    /**
     * Stop TTS when the displayed page or document changes. Not called from showPdfPage,
     * which also restores the current page after rotation.
     */
    fun stopTtsOnPageChange() {
        pdfTtsDelegate.stop()
    }

    /** Release TTS engine. Called from close(). */
    private fun releaseTts() {
        pdfTtsDelegate.release()
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────────

    /**
     * S1549: re-point at a re-inflated hierarchy. The renderer, the open file descriptor and the
     * current page index stay untouched - only the views this manager writes into are replaced, so
     * the caller re-renders the current page afterwards.
     */
    override fun rebindLayoutRoot(newRoot: View) {
        // The selection overlay was inflated into the discarded tree; drop it before losing the
        // container that owns it, otherwise the mode stays "on" with no view behind it.
        if (pdfTextSelectionManager.isInTextSelectionMode()) {
            pdfTextSelectionManager.exitTextSelectionMode()
        }
        safeViews.photoView.removeOnLayoutChangeListener(rotationCarryLayoutListener)
        findManager.onViewsReplaced()
        // The fullscreen overlay and the scrolling page list belong to the discarded tree.
        exitFullscreenMode()
        safeViews.pdfScrollRecyclerView.adapter = null
        super.rebindLayoutRoot(newRoot)
        safeViews.rebindRoot(newRoot)
        pdfTextSelectionManager.rebindLayoutRoot(newRoot)
        bindPageViewListeners()
        bindOverlayListeners()
    }

    /** S1549: draws the open document into a re-inflated tree, in the reading mode it was in. */
    fun rerenderAfterRebind() {
        safeViews.btnCopyTextCmd.setOnClickListener { copyPageTextToClipboard() }
        if (isScrollMode) setupScrollMode(currentPdfPageIndex) else showPdfPage(currentPdfPageIndex)
    }

    /** Close PDF renderer and release resources. Saves current page position before closing. */
    fun close() {
        // Save position before closing
        saveCurrentPagePosition()

        // Cancel any in-flight page render (C2 fix)
        pageRenderJob?.cancel()
        pageRenderJob = null

        pdfLinkAndSearchManager.clearDocumentState()
        findManager.onDocumentChanged()

        // Detach adapter BEFORE closing renderer to trigger onViewRecycled → cancel render jobs (C1 fix)
        safeViews.pdfScrollRecyclerView.adapter = null
        pdfPageAdapter?.invalidateCache()
        pdfPageAdapter = null
        bitmapCache?.clear()
        bitmapCache = null

        // S1355: the PhotoView is the host's, so it survives this manager - leaving the layout-change
        // listener attached would keep the manager and its bitmaps reachable past teardown.
        safeViews.photoView.removeOnLayoutChangeListener(rotationCarryLayoutListener)

        safeViews.photoView.setImageBitmap(null)
        closePdfRenderer()
        currentPageBitmap = null
        carriedPageMatrix.reset()
        hasCarriedPageMatrix = false
        translationEnabled = false
        currentPdfPath = null
        releaseTts()
    }

    /** Save current PDF page position for later restoration. Uses playback position repository (page number stored as position, page count as duration). */
    private fun saveCurrentPagePosition() {
        val path = currentPdfPath ?: return
        if (pdfPageCount <= 0) return

        coroutineScope.launch(ioDispatcher) {
            try {
                // Store page index as position, page count as duration
                playbackPositionRepository.savePosition(
                    filePath = path,
                    position = currentPdfPageIndex.toLong(),
                    duration = pdfPageCount.toLong()
                )
            } catch (e: Exception) {
                e.errorUnlessCancellation("PDF: Failed to save page position")
            }
        }
    }

    // ========== Private Helper Methods ==========

    /**
     * Push a freshly rendered [bitmap] into the PhotoView, carrying the zoom across the swap.
     *
     * S1355: the swap runs PhotoView's resetMatrix() more than once, and each reset fires the
     * OnMatrixChangeListener with an identity supplementary matrix. That listener keeps the carry
     * current for rotation, so the whole swap is fenced by [isSwappingPageBitmap] - without the fence
     * the reset would overwrite the carry captured here and the S1327 page-turn transfer would die.
     */
    private fun swapRenderedPageBitmap(bitmap: Bitmap, index: Int) {
        isSwappingPageBitmap = true
        try {
            if (safeViews.photoView.drawable != null) {
                safeViews.photoView.getSuppMatrix(carriedPageMatrix)
                hasCarriedPageMatrix = true
            }

            // S3776: detach the old bitmap from the view; it is never recycled here - an
            // OCR/translate/share coroutine or the Lens overlay may still hold it.
            safeViews.photoView.setImageBitmap(null)

            safeViews.photoView.setImageBitmap(bitmap)

            // S0196 Phase 04: emit once on the first successful page push to the view.
            if (!firstPageRenderedLogged) {
                firstPageRenderedLogged = true
                Timber.d("PdfViewerManager: firstPageRendered index=$index pageCount=$pdfPageCount")
            }

            // Apply color filter (night mode / sepia)
            safeViews.photoView.colorFilter = PdfColorConversion.getColorFilter(currentColorMode)

            // Store bitmap for translation
            currentPageBitmap = bitmap

            // S1327: restore only after currentPageBitmap is assigned - writing the supplementary
            // matrix fires the OnMatrixChangeListener from init, which reads currentPageBitmap.
            if (hasCarriedPageMatrix) {
                safeViews.photoView.setSuppMatrix(carriedPageMatrix)
            }
        } finally {
            isSwappingPageBitmap = false
        }
    }

    /** S1549: exposes the held page index so a host re-inflate can re-render it on the fresh tree. */
    fun currentPageIndex(): Int = currentPdfPageIndex

    fun showPdfPage(index: Int) {
        if (pdfRenderer == null || pdfPageCount == 0) return
        if (index < 0 || index >= pdfPageCount) return

        requestedPageIndex = index

        // Cancel previous render job to prevent race condition (C2 fix)
        pageRenderJob?.cancel()

        // Show progress bar while rendering page (prevents "frozen" UI during heavy rendering)
        safeViews.playerProgressBar.isVisible = true

        // Clear translation overlays IMMEDIATELY when starting page change
        // This prevents old translations from briefly showing during page transition
        clearTranslationOverlays()

        // Perform page rendering on single-thread dispatcher (M7 fix: PdfRenderer is not thread-safe)
        pageRenderJob = coroutineScope.launch(pdfDispatcher) {
            try {
                // Close previous page before opening new one (C3 fix: sequential on single thread)
                currentPdfPage?.close()
                currentPdfPage = null

                val page = pdfRenderer?.openPage(index) ?: return@launch
                currentPdfPage = page

                // Calculate render size with safety limits to prevent OOM crashes
                // Base: 2x screen width for zoom quality, but cap at 2560px max dimension
                val screenWidth = root.resources.displayMetrics.widthPixels
                val desiredWidth = screenWidth * 2
                val aspectRatio = page.height.toFloat() / page.width.toFloat()

                // Calculate dimensions respecting aspect ratio
                var width = desiredWidth
                var height = (width * aspectRatio).toInt()

                // Safety limit: max 2560px on longest side (prevents 100MB+ bitmaps)
                val MAX_DIMENSION = 2560
                if (width > MAX_DIMENSION || height > MAX_DIMENSION) {
                    if (width > height) {
                        width = MAX_DIMENSION
                        height = (width * aspectRatio).toInt()
                    } else {
                        height = MAX_DIMENSION
                        width = (height / aspectRatio).toInt()
                    }
                }

                // Create new bitmap (in background thread to avoid UI freeze)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                // White background for PDF pages
                bitmap.eraseColor(Color.WHITE)

                // CRITICAL: Render page in background (this is the heavy operation)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                // Close page immediately after render - PdfRenderer allows only ONE page open at a time. Leaving it open blocks PdfRendererWrapper used by thumbnail navigation, causing thumbnails to never load (openPage throws, returns null silently).
                currentPdfPage?.close()
                currentPdfPage = null

                // Extract PDF link annotations for tap-to-open (API 35+, fast - no OCR needed)
                if (Build.VERSION.SDK_INT >= 35) {
                    pdfLinkAndSearchManager.extractLinksNative(currentPdfFile!!, index, width, height)
                }

                // Switch to main thread to update UI
                withContext(Dispatchers.Main) {
                    swapRenderedPageBitmap(bitmap, index)

                    currentPdfPageIndex = index
                    findManager.onPageRendered(index)
                    safeViews.tvPdfPageIndicatorOrNull?.text = "${index + 1} / $pdfPageCount"

                    // Hide progress bar AFTER page is fully rendered and displayed
                    // Use post() to ensure bitmap is actually drawn before hiding progress
                    safeViews.photoView.post {
                        safeViews.playerProgressBar.isVisible = false
                    }

                    saveCurrentPagePosition()

                    safeViews.btnPdfPrevPage.isEnabled = index > 0
                    safeViews.btnPdfPrevPage.alpha = if (index > 0) 1.0f else 0.5f

                    safeViews.btnPdfNextPage.isEnabled = index < pdfPageCount - 1
                    safeViews.btnPdfNextPage.alpha = if (index < pdfPageCount - 1) 1.0f else 0.5f

                    // Auto-translate new page if translation is enabled
                    if (translationEnabled) {
                        translateCurrentPage()
                    }
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("Error rendering PDF page")
                withContext(Dispatchers.Main) {
                    safeViews.playerProgressBar.isVisible = false
                    callback.showError(root.context.getString(R.string.pdf_page_render_failed))
                }
            }
        }
    }

    /** Enter fullscreen mode to view current PDF page with zoom/pan support. Hides all controls and shows only the page bitmap in a PhotoView. */
    private fun enterFullscreenMode() {
        val bitmap = currentPageBitmap ?: return

        isFullscreenMode = true

        // Hide all UI elements for immersive viewing
        callback.onEnterFullscreenMode()

        // Show fullscreen overlay with current page bitmap
        safeViews.pdfFullscreenPhotoView?.setImageBitmap(bitmap)
        safeViews.pdfFullscreenPhotoView?.setScale(1f, true)
        safeViews.pdfFullscreenOverlay?.isVisible = true
    }

    /** Public entry to PDF page-fullscreen, reachable from the overflow `menu_fullscreen` item. Decouples fullscreen from the long-press gesture, which now opens text selection. */
    fun requestPdfFullscreen() {
        enterFullscreenMode()
    }

    /** Exit fullscreen mode and return to normal PDF viewing with controls. */
    fun exitFullscreenMode() {
        if (!isFullscreenMode) return

        isFullscreenMode = false
        safeViews.pdfFullscreenOverlay?.isVisible = false
        safeViews.pdfFullscreenPhotoView?.setImageBitmap(null)

        // Restore UI elements
        callback.onExitFullscreenMode()
    }

    /** Check if fullscreen mode is active (for back button handling) */
    fun isInFullscreenMode(): Boolean = isFullscreenMode

    /** Check if PDF is currently active (renderer is open). Used by gesture handlers to route PDF-specific gestures. */
    fun isPdfActive(): Boolean = pdfRenderer != null

    /**
     * S1273: whether a swipe may currently turn a page. False in scroll mode, where the RecyclerView
     * owns vertical movement and a page-turn gesture would fight it.
     */
    fun isPageSwipeEnabled(): Boolean = pdfRenderer != null && !isScrollMode

    /** S1273: turn one page in [next] direction. Entry point for gesture-driven paging. */
    fun turnPage(next: Boolean) {
        if (next) showNextPage() else showPreviousPage()
    }

    /**
     * Handle a PDF fling: a horizontal swipe steps the zoom (S0949).
     *
     * S1273 moved page turns to [PdfPageSwipeDetector]. PhotoView withholds this callback above
     * scale 1.0, for multi-touch, and below the platform fling velocity, so it can never see the
     * gestures that turn a page - only the unzoomed horizontal flick that survives those guards.
     * Wired from each host's PhotoView single-fling listener; returns true if handled.
     */
    fun handlePdfFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float): Boolean {
        if (pdfRenderer == null || e1 == null || isScrollMode) {
            return false
        }

        val diffY = e2.y - e1.y
        val diffX = e2.x - e1.x
        val swipeThreshold = (root.width * PDF_SWIPE_THRESHOLD_FRACTION).toInt()
            .coerceAtLeast(PDF_MIN_SWIPE_THRESHOLD_PX)
        var handled = false
        if (abs(diffX) > abs(diffY) && abs(diffX) > swipeThreshold &&
            abs(velocityX) > PDF_SWIPE_VELOCITY_THRESHOLD
        ) {
            // S0949: horizontal swipe = zoom step (right = in, left = out), clamped to 0.3x..10x.
            stepPdfZoom(zoomIn = diffX > 0)
            handled = true
        }
        return handled
    }

    /**
     * S0949: shared PDF zoom-step - one multiplicative step clamped to 0.3x..10x.
     * Drives the horizontal-swipe gesture and the on-screen zoom buttons so both hosts share one range.
     */
    fun stepPdfZoom(zoomIn: Boolean) {
        if (pdfRenderer == null) return
        val factor = if (zoomIn) PDF_ZOOM_STEP_FACTOR else 1f / PDF_ZOOM_STEP_FACTOR
        val pageList = safeViews.pdfScrollRecyclerView as? ZoomablePageListView
        if (isScrollMode && pageList != null) {
            // S5366: the PhotoView is hidden in scroll mode; the page list zooms instead.
            pageList.stepZoom(factor)
        } else {
            val photoView = safeViews.photoView
            photoView.setScale((photoView.scale * factor).coerceIn(PDF_MIN_SCALE, PDF_MAX_SCALE), true)
        }
    }

    /** Handle long press gesture: open the text-selection overlay for the current page, pre-selecting the word under the long-press point (view coordinates). Returns true if handled (PDF active), false otherwise. */
    fun handlePdfLongPress(x: Float, y: Float): Boolean {
        if (pdfRenderer != null && currentPageBitmap != null) {
            openPdfTextSelection(x, y)
            return true
        }
        return false
    }

    /** Single entry to the PDF text-selection overlay, shared by the TXT button (no point) and the long-press gesture (with the touch point). Shows the text-extraction toast, then opens the overlay; a non-NaN point pre-selects the nearest word. */
    private fun openPdfTextSelection(x: Float = Float.NaN, y: Float = Float.NaN) {
        android.widget.Toast.makeText(
            root.context,
            root.context.getString(R.string.pdf_text_extracting),
            android.widget.Toast.LENGTH_SHORT
        ).show()
        val point = if (!x.isNaN() && !y.isNaN()) android.graphics.PointF(x, y) else null
        pdfTextSelectionManager.enterTextSelectionMode(
            pageIndex = currentPdfPageIndex,
            currentBitmap = currentPageBitmap,
            pdfRenderer = pdfRenderer,
            point
        )
    }

    /**
     * S3996: every PDF translation result lands in the card over the page. The generic text viewer
     * hid the PhotoView, and in the standalone document host its callback is a no-op. The selection
     * overlay sits above the card at the same elevation, so it is closed first.
     */
    private fun showTranslationCard(text: String) {
        pdfTextSelectionManager.exitTextSelectionMode()
        safeViews.translationLensOverlay.isVisible = false
        safeViews.tvTranslatedText.text = text
        safeViews.translationOverlay.isVisible = true
    }

    /** Clear all translation overlays (both normal and Lens style) Used when changing pages to prevent old translations from showing */
    private fun clearTranslationOverlays() {
        safeViews.translationOverlay.isVisible = false
        safeViews.tvTranslatedText.text = ""

        safeViews.translationLensOverlay.isVisible = false
        safeViews.translationLensOverlay.clear()

        // Hide font size controls when translation is inactive
        safeViews.btnTranslationFontDecrease?.visibility = android.view.View.GONE
        safeViews.btnTranslationFontIncrease?.visibility = android.view.View.GONE

        // Close text selection overlay on page change
        pdfTextSelectionManager.exitTextSelectionMode()
    }

    fun updateButtonVisibility() {
        coroutineScope.launch(ioDispatcher) {
            val settings = settingsRepository.getSettings().first()
            withContext(Dispatchers.Main) {
                // Only HIDE buttons if feature is disabled in settings
                // CommandPanelController controls showing buttons based on orientation
                if (!settings.enableTranslation) safeViews.btnTranslatePdfCmd.isVisible = false
                if ("lens" !in settings.enabledShareTargets) safeViews.btnGoogleLensPdfCmd.isVisible = false
                if (!settings.enableOcr) safeViews.btnOcrPdfCmd.isVisible = false
                // btnSearchPdfCmd visibility controlled by CommandPanelController
            }
        }
    }

    private fun closePdfRenderer() {
        exitFullscreenMode()
        pdfTextSelectionManager.exitTextSelectionMode()
        safeViews.btnSelectTextPdf?.isVisible = false
        // S3776: capture the instances this close owns and free the fields at once - a document
        // opened after this call builds its own renderer and is never closed by this task.
        val pageToClose = currentPdfPage
        val rendererToClose = pdfRenderer
        val pfdToClose = pdfParcelFileDescriptor
        val wrapperToClose = rendererWrapper
        currentPdfPage = null
        pdfRenderer = null
        pdfParcelFileDescriptor = null
        rendererWrapper = null
        if (rendererToClose == null) return
        // S3776: cancel does not stop a render already inside page.render(). Queue the close on
        // the same serial dispatcher behind any in-flight page-mode render; closeLocked() then
        // holds back the scroll-mode renders that run on the IO dispatcher under the wrapper mutex.
        coroutineScope.launch(NonCancellable + pdfDispatcher) {
            try {
                pageToClose?.close()
                if (wrapperToClose != null) {
                    wrapperToClose.closeLocked()
                } else {
                    rendererToClose.close()
                }
                pfdToClose?.close()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error closing PDF renderer")
            }
        }
    }

    /** Called on single-tap in page mode. Delegates to [PdfLinkAndSearchManager]. Returns true if a link was found and opened. */
    fun handlePdfTap(tapX: Float, tapY: Float): Boolean =
        pdfLinkAndSearchManager.handlePdfTap(
            tapX = tapX,
            tapY = tapY,
            currentPageIndex = currentPdfPageIndex,
            currentBitmap = currentPageBitmap,
            isScrollMode = isScrollMode,
            pdfRendererActive = pdfRenderer != null
        )

    /** Share current PDF page to Google Lens for visual search/text recognition. Saves current page bitmap to temp file and delegates to activity callback. */
    fun shareCurrentPageToGoogleLens() {
        pdfLinkAndSearchManager.shareCurrentPageToGoogleLens(getCurrentPageBitmap())
    }

    companion object {
        // S0949: shared PDF zoom-step contract. Range 0.3x..10x, one multiplicative step per swipe/button.
        private const val PDF_MIN_SCALE = 0.3f
        private const val PDF_MEDIUM_SCALE = 2.0f
        private const val PDF_MAX_SCALE = 10.0f
        private const val PDF_ZOOM_STEP_FACTOR = 1.5f
        private const val SCROLL_RERENDER_ZOOM = 1.5f
        private const val SCROLL_RENDER_FACTOR = 2

        private const val PDF_SWIPE_THRESHOLD_FRACTION = 0.05f
        private const val PDF_MIN_SWIPE_THRESHOLD_PX = 50
        private const val PDF_SWIPE_VELOCITY_THRESHOLD = 100
    }
}
