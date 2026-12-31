package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CapabilityAvailabilityAccessor
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.text.BinaryContentDetector
import com.sza.fastmediasorter.utils.CharsetDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.Charset

/**
 * UI setup + IO load + first-page render for a text file in [TextViewerManager]. Extracted to keep
 * the host class under the 1000-LOC budget. S0380: decoupled from `ActivityPlayerUnifiedBinding` -
 * all views go through [PlayerBindingSafeViews] (media/overlay views via nullable `*OrNull`).
 */
@Suppress("LongParameterList") // the host's viewer state is passed as accessors, one per field it owns
internal class TextViewerLoader(
    private val context: Context,
    private val safeViews: PlayerBindingSafeViews,
    private val coroutineScope: CoroutineScope,
    private val settingsRepository: SettingsRepository,
    private val networkFileManager: NetworkFileManager,
    private val textNoteStagingRegistry: LocalStagingRegistry?,
    private val applyTextFontSize: () -> Unit,
    private val closePager: () -> Unit,
    private val showError: (String) -> Unit,
    private val setCurrentLocalFile: (File?) -> Unit,
    private val setOriginalTextWithoutNumbers: (String) -> Unit,
    private val setMarkdownRendered: (Boolean) -> Unit,
    private val setSyntaxHighlightingEnabled: (Boolean) -> Unit,
    private val setCurrentReaderTheme: (TextReaderTheme) -> Unit,
    private val setCurrentCharset: (Charset) -> Unit,
    private val setTextFilePager: (TextFilePager?) -> Unit,
    private val resolveTheme: (String) -> TextReaderTheme,
    private val renderPageContent: (String, Boolean, Int) -> Unit,
    private val updatePageIndicator: () -> Unit,
    private val isAutoOpenEditMode: () -> Boolean,
    private val clearAutoOpenEditMode: () -> Unit,
    private val enterEditMode: (Boolean) -> Unit,
    private val onTextCopyClicked: () -> Unit,
    private val contentNotices: TextContentNoticeManager,
    // S0704: non-null only in the unified player; null in standalone (direct progressBar write).
    private val loadingIndicatorCoordinator: PlayerLoadingIndicatorCoordinator? = null,
) {
    private var loadJob: Job? = null
    private var loadGeneration = 0L

    /** S0704: route the load spinner through the coordinator when present, else write directly. */
    private fun setTextLoadSpinner(visible: Boolean) {
        val coord = loadingIndicatorCoordinator
        if (coord != null) {
            if (visible) coord.show(LoadingSource.TEXT_LOAD) else coord.hide(LoadingSource.TEXT_LOAD)
        } else {
            safeViews.progressBarOrNull?.isVisible = visible
        }
    }

    fun load(mediaFile: MediaFile, isWritable: Boolean) {
        loadGeneration++
        val generation = loadGeneration
        loadJob?.cancel()
        closePager()
        contentNotices.reset()
        safeViews.imageViewOrNull?.isVisible = false
        safeViews.photoViewOrNull?.isVisible = false
        safeViews.playerViewOrNull?.isVisible = false
        safeViews.audioCoverArtViewOrNull?.isVisible = false
        safeViews.audioInfoOverlayOrNull?.isVisible = false
        safeViews.setVisibleIfPresent(R.id.pdfControlsLayout, false)
        safeViews.setVisibleIfPresent(R.id.btnTranslateImage, false)
        safeViews.setVisibleIfPresent(R.id.btnGoogleLensPdfCmd, false)
        safeViews.setVisibleIfPresent(R.id.btnOcrPdfCmd, false)
        safeViews.setVisibleIfPresent(R.id.btnTranslatePdfCmd, false)
        safeViews.setVisibleIfPresent(R.id.btnSearchPdfCmd, false)
        safeViews.setVisibleIfPresent(R.id.btnSearchEpubCmd, false)
        safeViews.setVisibleIfPresent(R.id.btnTranslateEpubCmd, false)
        safeViews.epubWebViewOrNull?.isVisible = false
        safeViews.setVisibleIfPresent(R.id.epubControlsLayout, false)
        safeViews.textViewerContainer.isVisible = true
        safeViews.textScrollView.isVisible = true
        safeViews.textEditContainer.isVisible = false
        safeViews.tvTextContent.text = ""
        setTextLoadSpinner(true)
        safeViews.btnCopyTextCmd.isVisible = true
        safeViews.btnCopyTextCmd.setOnClickListener { onTextCopyClicked() }
        safeViews.btnSearchTextCmd.isVisible = true
        applyTextFontSize()
        safeViews.btnEditTextCmd.isVisible = isWritable

        loadJob = coroutineScope.launch(Dispatchers.IO) {
            var pendingPager: TextFilePager? = null
            try {
                val settings = settingsRepository.getSettings().first()
                withContext(Dispatchers.Main) {
                    if (generation == loadGeneration) {
                        safeViews.btnTranslateTextCmd.isVisible =
                            CapabilityAvailabilityAccessor.isTranslationAvailable(context) && settings.enableTranslation
                    }
                }
                // S0189: new note may be registered as deferred - file is created on first Save, not when editor opens. Skip not-found error in that case and render empty buffer; auto-open edit mode is next step.
                val deferredStaged = textNoteStagingRegistry?.lookup(File(mediaFile.path))
                val file = if (deferredStaged != null) {
                    deferredStaged.localFile
                } else {
                    runCatching { networkFileManager.prepareFileForRead(mediaFile) }
                        .getOrElse { error ->
                            error.rethrowIfCancellation()
                            withContext(Dispatchers.Main) {
                                if (generation == loadGeneration) {
                                    showLoadFailure(context.getString(R.string.text_file_load_failed))
                                }
                            }
                            return@launch
                        }
                }

                if (!file.exists() && deferredStaged == null) {
                    withContext(Dispatchers.Main) {
                        if (generation == loadGeneration) {
                            showLoadFailure(context.getString(R.string.text_file_not_found))
                        }
                    }
                    return@launch
                }

                if (!file.exists()) {
                    // Deferred new note - render empty buffer without pager (no bytes to page).
                    val s = settingsRepository.getSettings().first()
                    withContext(Dispatchers.Main) {
                        if (generation != loadGeneration) return@withContext
                        setCurrentLocalFile(file)
                        setOriginalTextWithoutNumbers("")
                        setMarkdownRendered(s.markdownRendered)
                        setSyntaxHighlightingEnabled(s.syntaxHighlighting)
                        setCurrentReaderTheme(resolveTheme(s.textReaderTheme))
                        setTextLoadSpinner(false)
                        renderPageContent("", s.showTextLineNumbers, 1)
                        safeViews.textPageNavigation.isVisible = false
                        safeViews.tvTextEncodingIndicator.text = Charsets.UTF_8.name()
                        if (isAutoOpenEditMode()) {
                            clearAutoOpenEditMode()
                            enterEditMode(true)
                        }
                    }
                    return@launch
                }

                if (file.length() > TextFilePager.MAX_FILE_SIZE) {
                    val fileSizeMb = "%.1f MB".format(file.length().toDouble() / (1024 * 1024))
                    val maxSizeMb = "%.0f MB".format(TextFilePager.MAX_FILE_SIZE.toDouble() / (1024 * 1024))
                    withContext(Dispatchers.Main) {
                        if (generation != loadGeneration) return@withContext
                        setTextLoadSpinner(false)
                        safeViews.tvTextContent.text = context.getString(R.string.text_file_too_large, fileSizeMb, maxSizeMb)
                        safeViews.textPageNavigation.isVisible = false
                    }
                    return@launch
                }

                val detection = CharsetDetector.detectDetailed(file)
                val charset = detection.charset
                if (refusedAsBinary(file, charset, generation)) return@launch

                val pager = TextFilePager(file, charset)
                pendingPager = pager
                pager.open()
                val pageText = pager.readPage(0)
                val startLine = pager.getStartLineNumber(0)
                currentCoroutineContext().ensureActive()

                withContext(Dispatchers.Main) {
                    if (generation != loadGeneration) return@withContext
                    setCurrentCharset(charset)
                    setCurrentLocalFile(file)
                    setTextFilePager(pager)
                    pendingPager = null
                    setOriginalTextWithoutNumbers(pageText)
                    setMarkdownRendered(settings.markdownRendered)
                    setSyntaxHighlightingEnabled(settings.syntaxHighlighting)
                    setCurrentReaderTheme(resolveTheme(settings.textReaderTheme))
                    setTextLoadSpinner(false)
                    renderPageContent(pageText, settings.showTextLineNumbers, startLine)
                    applyPagingChrome(pager)
                    safeViews.tvTextEncodingIndicator.text = charset.name()
                    contentNotices.announceDetection(mediaFile.path, detection)
                    if (isAutoOpenEditMode()) {
                        clearAutoOpenEditMode()
                        enterEditMode(true)
                    }
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("Error loading text file")
                withContext(Dispatchers.Main) {
                    if (generation == loadGeneration) {
                        showLoadFailure(context.getString(R.string.text_file_display_error))
                    }
                }
            } finally {
                pendingPager?.close()
            }
        }
    }

    /** The page bar and the room it takes under the text; a paged file cannot be edited. */
    fun applyPagingChrome(pager: TextFilePager) {
        val multiPage = !pager.isSinglePage()
        safeViews.textPageNavigation.isVisible = multiPage
        val bottomPadding =
            if (multiPage) (PAGE_BAR_HEIGHT_DP * context.resources.displayMetrics.density).toInt() else 0
        safeViews.textScrollView.setPadding(
            safeViews.textScrollView.paddingLeft,
            safeViews.textScrollView.paddingTop,
            safeViews.textScrollView.paddingRight,
            bottomPadding,
        )
        if (multiPage) {
            updatePageIndicator()
            safeViews.btnEditTextCmd.isVisible = false
        }
    }

    /** @return true when [file] holds binary data, so the refusal takes the place of its text. */
    private suspend fun refusedAsBinary(file: File, charset: Charset, generation: Long): Boolean {
        val isBinary = BinaryContentDetector.isBinaryFile(file, charset)
        if (isBinary) {
            withContext(Dispatchers.Main) {
                if (generation == loadGeneration) showBinaryRefusal(file, charset)
            }
        }
        return isBinary
    }

    /** The file stays known to the host, so it can still be re-opened with another encoding. */
    private fun showBinaryRefusal(file: File, charset: Charset) {
        setCurrentCharset(charset)
        setCurrentLocalFile(file)
        setOriginalTextWithoutNumbers("")
        clearAutoOpenEditMode()
        setTextLoadSpinner(false)
        safeViews.tvTextEncodingIndicator.text = charset.name()
        contentNotices.refuse()
    }

    private fun showLoadFailure(message: String) {
        setTextLoadSpinner(false)
        safeViews.tvTextContent.text = message
        safeViews.textPageNavigation.isVisible = false
        showError(message)
    }

    private companion object {
        const val PAGE_BAR_HEIGHT_DP = 48
    }
}
