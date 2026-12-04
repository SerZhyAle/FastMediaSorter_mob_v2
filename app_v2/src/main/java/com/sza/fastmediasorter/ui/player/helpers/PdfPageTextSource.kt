package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.ocr.OcrTextBlock
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Searchable text of one page. [words] is empty for a native text layer, whose geometry is read per match. */
internal data class PdfPageContent(
    val text: String,
    val words: List<PdfWord> = emptyList(),
    val isNative: Boolean = false,
)

/**
 * Content of PDF pages for find: the native text layer where the platform exposes it, recognition of a page
 * render otherwise (a scanned page carries no layer at any API level).
 *
 * Main-thread confined. An extraction runs in [scope] rather than in the caller's job, so a search
 * cancelled by the next keystroke does not restart a recognition already under way.
 */
internal class PdfPageTextSource(
    private val scope: CoroutineScope,
    private val readNative: suspend (pageIndex: Int) -> String,
    private val recognize: suspend (pageIndex: Int) -> PdfPageContent?,
) {
    private val pages = mutableMapOf<Int, Deferred<PdfPageContent?>>()

    /**
     * Content of one page; null when the page has no text layer and recognition could not run, or was left
     * out through [mayRecognize].
     */
    suspend fun contentOf(pageIndex: Int, mayRecognize: Boolean = true): PdfPageContent? {
        if (!mayRecognize && pageIndex !in pages) return nativeContent(pageIndex)
        val pending = pages.getOrPut(pageIndex) { scope.async { extract(pageIndex) } }
        val content = pending.await()
        // A failure is not kept: the recognition engine may be installed a moment later.
        if (content == null && pages[pageIndex] === pending) pages.remove(pageIndex)
        return content
    }

    /** Drops every page; call when the document changes. */
    fun clear() {
        pages.values.forEach { it.cancel() }
        pages.clear()
    }

    private suspend fun nativeContent(pageIndex: Int): PdfPageContent? =
        readNative(pageIndex).takeIf { it.isNotBlank() }?.let { PdfPageContent(it, isNative = true) }

    // A failure must stay inside the deferred: the awaiting search treats it as a page that could not be read.
    private suspend fun extract(pageIndex: Int): PdfPageContent? =
        runCatching { nativeContent(pageIndex) ?: recognize(pageIndex) }.getOrElse {
            it.errorUnlessCancellation("PdfPageTextSource: text extraction failed for page $pageIndex")
            null
        }
}

/**
 * [PdfPageTextSource] over the open renderer. Both reads run on [renderDispatcher], which serializes
 * them against page-mode rendering, and under the wrapper mutex, which serializes them against
 * scroll-mode and thumbnail rendering.
 */
internal fun rendererPageTextSource(
    scope: CoroutineScope,
    wrapper: () -> PdfRendererWrapper?,
    renderDispatcher: CoroutineDispatcher,
    settingsRepository: SettingsRepository,
    translationManager: TranslationManager,
): PdfPageTextSource = PdfPageTextSource(
    scope = scope,
    readNative = { pageIndex ->
        val renderer = wrapper()
        if (Build.VERSION.SDK_INT >= PdfNativeTextLayout.API_NATIVE_PDF_TEXT && renderer != null) {
            withContext(renderDispatcher) { renderer.extractNativeText(pageIndex) }
        } else {
            ""
        }
    },
    recognize = { pageIndex ->
        val renderer = wrapper()
        val bitmap = withContext(renderDispatcher) { renderer?.renderPage(pageIndex, OCR_RENDER_WIDTH) }
        when {
            renderer == null -> null
            // A page the renderer refuses has nothing to read; that says nothing about recognition itself.
            bitmap == null -> PdfPageContent("")
            else -> {
                val settings = settingsRepository.getSettings().first()
                val language = TranslationManager.languageCodeToMLKit(settings.effectiveOcrLanguage())
                val lines = withContext(Dispatchers.IO) { translationManager.recognizeTextLines(bitmap, language) }
                val content = lines?.let { recognizedPageContent(it, bitmap.width, bitmap.height) }
                // Recycled only after a normal return: a cancelled recognition may still be reading it.
                bitmap.recycle()
                content
            }
        }
    },
)

/** Page content from recognised [lines]; boxes become fractions of the [width] x [height] render. */
internal fun recognizedPageContent(lines: List<OcrTextBlock>, width: Int, height: Int): PdfPageContent {
    val pieces = lines.flatMap { line ->
        line.words?.takeIf { it.isNotEmpty() }?.map { it.text to it.boundingBox }
            ?: listOf(line.text to line.boundingBox)
    }
    val text = StringBuilder()
    val words = mutableListOf<PdfWord>()
    for ((raw, box) in pieces) {
        val word = TranslationTextUtils.cleanOcrText(raw)
        if (word.isNotEmpty()) {
            if (text.isNotEmpty()) text.append(' ')
            val start = text.length
            text.append(word)
            words.add(PdfWord(start, text.length, box.toMarkBox(width, height)))
        }
    }
    return PdfPageContent(text.toString(), words)
}

internal fun Rect.toMarkBox(width: Int, height: Int): PdfMarkBox = RectF(this).toMarkBox(width, height)

internal fun RectF.toMarkBox(width: Int, height: Int): PdfMarkBox =
    PdfMarkBox(left / width, top / height, right / width, bottom / height)

private const val OCR_RENDER_WIDTH = 1600
