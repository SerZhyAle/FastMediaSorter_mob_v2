package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import com.googlecode.tesseract.android.ResultIterator
import com.googlecode.tesseract.android.TessBaseAPI
import com.sza.fastmediasorter.domain.ocr.OcrModelTier
import com.sza.fastmediasorter.domain.ocr.OcrTextBlock
import com.sza.fastmediasorter.domain.ocr.OcrWord
import com.sza.fastmediasorter.domain.ocr.OfflineOcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale

/**
 * Manages Tesseract OCR engine for offline text recognition.
 * Provides better support for Cyrillic than ML Kit's Latin recognizer.
 * Opens only models [TesseractModelManager] published and verified; it never downloads.
 */
class TesseractManager(private val context: Context) : OfflineOcrEngine {

    // TessBaseAPI is not thread-safe and this engine is one singleton shared by every open player, so init,
    // recognition and teardown of the native handle all run under this lock; the fields below need no @Volatile.
    private val engineLock = Mutex()

    // Set by release() while a recognition holds the lock; the holder frees the engine on its way out, because
    // recycling under a live native call crashes the process.
    @Volatile
    private var releasePending = false

    private var tessApi: TessBaseAPI? = null
    private var isInitialized = false

    // Only a missing native library is permanent for the process; a download or model failure is per language
    // and retried after LANGUAGE_RETRY_BACKOFF_MS, so one offline attempt does not disable OCR until restart.
    private var nativeLibraryUnavailable = false
    private val languageFailedAt = HashMap<String, Long>()
    private var currentLanguage: String = "" // Track current language to allow re-init

    private val modelManager by lazy { TesseractModelManager(context) }

    companion object {
        // Spaces out retries so an overlay re-requesting OCR offline does not re-run a failing download each call.
        private const val LANGUAGE_RETRY_BACKOFF_MS = 10_000L
        private val WHITESPACE_RUN = Regex("\\s+")
    }

    /**
     * Initialize Tesseract engine for specific language.
     * @param language Language code: "rus" for Russian, "eng" for English, etc.
     * Caller must hold [engineLock].
     * @return true if initialization successful
     */
    private suspend fun initLocked(language: String): Boolean {
        // Re-initialize if language changed
        if (isInitialized && currentLanguage != language) {
            Timber.d("Language changed from $currentLanguage to $language, re-initializing")
            releaseEngine()
        }
        // A pack removed from Extensions while the engine held it must not keep serving recognition.
        if (isInitialized && !withContext(Dispatchers.IO) { modelManager.isAnyTierInstalled(language) }) {
            Timber.i("Model for %s is gone, releasing the engine", language)
            releaseEngine()
        }

        return when {
            isInitialized -> true
            nativeLibraryUnavailable -> false
            isLanguageInBackoff(language) -> false
            else -> initEngine(language).also { success -> recordInitOutcome(language, success) }
        }
    }

    private fun isLanguageInBackoff(language: String): Boolean {
        val failedAt = languageFailedAt[language] ?: return false
        return SystemClock.elapsedRealtime() - failedAt < LANGUAGE_RETRY_BACKOFF_MS
    }

    /** Caller must hold [engineLock]. */
    private fun recordInitOutcome(language: String, success: Boolean) {
        if (success) {
            languageFailedAt.remove(language)
            return
        }
        languageFailedAt[language] = SystemClock.elapsedRealtime()
        // The next attempt constructs a fresh engine, so the uninitialised one must be freed here or it leaks.
        val failedApi = tessApi ?: return
        tessApi = null
        try {
            failedApi.recycle()
        } catch (e: Exception) {
            Timber.w(e, "Could not recycle Tesseract engine after failed init for %s", language)
        }
    }

    /**
     * Build the native engine for [language] from a published model, accurate tier first, then fast. Never
     * downloads: a missing pack is reported by the recognition layer and fetched only from Extensions
     * (`OCR-OVERLAY` 1.5 F112 rule 3). Caller must hold [engineLock].
     */
    private suspend fun initEngine(language: String): Boolean =
        withContext(Dispatchers.IO) {
            // S0923: TessBaseAPI() triggers the native static initializer (System.loadLibrary of
            // jpeg/pngx/leptonica/tesseract). On a device where the delivered libs are not
            // name-resolvable it throws UnsatisfiedLinkError - a LinkageError, not an Exception - which
            // the catch (Exception) below would not catch. Guard it so it degrades to init-failure.
            tessApi = newTessBaseApiOrNull()
            if (tessApi == null) {
                nativeLibraryUnavailable = true
                return@withContext false
            }
            listOf(OcrModelTier.BEST, OcrModelTier.FAST)
                .filter { modelManager.isModelInstalled(language, it) }
                .any { tier -> initFromTier(language, tier) }
        }

    /** Caller must hold [engineLock] and run on IO. */
    private fun initFromTier(language: String, tier: OcrModelTier): Boolean {
        val success = try {
            tessApi?.init(modelManager.getDataDir(tier).absolutePath, language) ?: false
        } catch (e: Exception) {
            Timber.w(e, "Tesseract init threw for %s/%s", language, tier)
            false
        }
        if (success) {
            isInitialized = true
            currentLanguage = language
            Timber.d("Tesseract initialized for %s/%s", language, tier)
            logPageSegMode(tier.name.lowercase(Locale.ROOT))
            return true
        }
        // A verified file the engine still rejects is incompatible: drop it so Extensions offers it again.
        Timber.w("Tesseract rejected the %s/%s model; removing it", language, tier)
        modelManager.deleteModel(language, tier)
        recreateEngine()
        return false
    }

    private fun recreateEngine() {
        try {
            tessApi?.recycle()
        } catch (e: Exception) {
            Timber.w(e, "Could not recycle Tesseract engine after a rejected model")
        }
        tessApi = newTessBaseApiOrNull()
    }

    /**
     * Record which page segmentation mode this build actually recognises in, on the [modelPath] init path
     * that just succeeded.
     *
     * Nothing in this project ever calls `setPageSegMode`, so the mode is whatever the native default is -
     * and that default is not readable from the 4.8.0 artefact statically, only from a live instance. It
     * matters because every threshold the OCR overlay accuracy exchange offers was bracketed at PSM 3
     * (`PSM_AUTO`), and a constant measured under one layout analysis does not transfer to another. The two
     * init paths are logged separately because neither is guaranteed to leave the engine in the same state.
     */
    private fun logPageSegMode(modelPath: String) {
        val mode = tessApi?.pageSegMode ?: return
        Timber.i("Tesseract page segmentation mode on the %s path: %d (%s)", modelPath, mode, pageSegModeName(mode))
    }

    /** Name of [mode] as the engine's own enum spells it, or `unknown` for a value the artefact does not name. */
    private fun pageSegModeName(mode: Int): String = when (mode) {
        TessBaseAPI.PageSegMode.PSM_OSD_ONLY -> "PSM_OSD_ONLY"
        TessBaseAPI.PageSegMode.PSM_AUTO_OSD -> "PSM_AUTO_OSD"
        TessBaseAPI.PageSegMode.PSM_AUTO_ONLY -> "PSM_AUTO_ONLY"
        TessBaseAPI.PageSegMode.PSM_AUTO -> "PSM_AUTO"
        TessBaseAPI.PageSegMode.PSM_SINGLE_COLUMN -> "PSM_SINGLE_COLUMN"
        TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK_VERT_TEXT -> "PSM_SINGLE_BLOCK_VERT_TEXT"
        TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK -> "PSM_SINGLE_BLOCK"
        TessBaseAPI.PageSegMode.PSM_SINGLE_LINE -> "PSM_SINGLE_LINE"
        TessBaseAPI.PageSegMode.PSM_SINGLE_WORD -> "PSM_SINGLE_WORD"
        TessBaseAPI.PageSegMode.PSM_CIRCLE_WORD -> "PSM_CIRCLE_WORD"
        TessBaseAPI.PageSegMode.PSM_SINGLE_CHAR -> "PSM_SINGLE_CHAR"
        TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT -> "PSM_SPARSE_TEXT"
        TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT_OSD -> "PSM_SPARSE_TEXT_OSD"
        TessBaseAPI.PageSegMode.PSM_RAW_LINE -> "PSM_RAW_LINE"
        else -> "unknown"
    }

    /**
     * Construct [TessBaseAPI], catching the native static-initializer failure as a [LinkageError]
     * (S0923). Returns null when the Tesseract native library cannot be loaded on this device, so the
     * caller degrades to init-failure instead of crashing the process.
     */
    private fun newTessBaseApiOrNull(): TessBaseAPI? =
        try {
            TessBaseAPI()
        } catch (e: LinkageError) {
            Timber.w(e, "Tesseract native library unavailable on this device")
            null
        }

    /**
     * Recognize text from bitmap using Tesseract.
     * @param bitmap Image to process
     * @param languageCode Language code: "rus", "eng", etc.
     * @return Recognized text or null
     */
    override suspend fun recognizeText(bitmap: Bitmap, languageCode: String): String? = withEngine {
        if (!initLocked(languageCode)) return@withEngine null

        withContext(Dispatchers.Default) {
            try {
                val preparedBitmap = prepareBitmapForTesseract(bitmap)
                if (preparedBitmap == null) {
                    Timber.w("Tesseract recognition skipped: bitmap is invalid")
                    return@withContext null
                }

                tessApi?.setImage(preparedBitmap)
                val text = tessApi?.utF8Text
                tessApi?.clear()
                text
            } catch (e: Exception) {
                if (isNonCriticalBitmapReadError(e)) {
                    Timber.w("Tesseract recognition skipped: failed to read bitmap")
                } else {
                    Timber.e(e, "Tesseract recognition failed")
                }
                null
            }
            // NOTE: Do NOT recycle preparedBitmap here.
            // Tesseract native code may still hold a reference after cancellation → SIGSEGV.
        }
    }

    /**
     * Recognize text blocks with coordinates.
     * @param bitmap Image to process
     * @param languageCode Language code: "rus", "eng", etc.
     */
    override suspend fun recognizeTextBlocks(bitmap: Bitmap, languageCode: String): List<OcrTextBlock>? = withEngine {
        if (!initLocked(languageCode)) return@withEngine null

        withContext(Dispatchers.Default) {
            try {
                val preparedBitmap = prepareBitmapForTesseract(bitmap)
                if (preparedBitmap == null) {
                    Timber.w("Tesseract block recognition skipped: bitmap is invalid")
                    return@withContext null
                }

                tessApi?.setImage(preparedBitmap)
                // Force recognition to populate results
                tessApi?.utF8Text 
                
                val iterator = tessApi?.resultIterator
                if (iterator == null) {
                    Timber.w("Tesseract resultIterator is null")
                    return@withContext null
                }
                
                Timber.d("TRANSLATION_DEBUG: Tesseract iteration START")
                val blocks = collectLinesWithWords(iterator)
                Timber.d("TRANSLATION_DEBUG: Tesseract iteration END - collected ${blocks.size} lines")
                
                // Filter duplicates and merge overlapping blocks
                val filteredBlocks = filterDuplicateAndOverlappingBlocks(blocks)
                Timber.d("TRANSLATION_DEBUG: After filtering: ${filteredBlocks.size} blocks (removed ${blocks.size - filteredBlocks.size} duplicates)")
                
                tessApi?.clear()
                filteredBlocks
            } catch (e: Exception) {
                if (isNonCriticalBitmapReadError(e)) {
                    Timber.w("Tesseract block recognition skipped: failed to read bitmap")
                } else {
                    Timber.e(e, "Tesseract block recognition failed")
                }
                null
            }
            // NOTE: Do NOT recycle preparedBitmap here.
            // Tesseract native code may still hold a reference after cancellation → SIGSEGV.
        }
    }

    private fun prepareBitmapForTesseract(bitmap: Bitmap): Bitmap? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return null
        }

        return if (bitmap.config == Bitmap.Config.ARGB_8888 && !bitmap.isPremultiplied) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    private fun isNonCriticalBitmapReadError(error: Throwable): Boolean {
        val message = error.message ?: ""
        return error is RuntimeException && message.contains("Failed to read bitmap", ignoreCase = true)
    }

    /** Run [block] holding [engineLock], then honour a release that arrived while it ran. */
    private suspend fun <T> withEngine(block: suspend () -> T): T =
        try {
            engineLock.withLock { block() }
        } finally {
            drainPendingRelease()
        }

    override fun release() {
        releasePending = true
        drainPendingRelease()
    }

    /**
     * Free the engine when a release is pending and no recognition holds it. A holder that is mid-call makes
     * tryLock fail here and runs this itself after unlocking, so a request is never lost.
     */
    private fun drainPendingRelease() {
        if (!releasePending || !engineLock.tryLock()) return
        try {
            if (releasePending) {
                releasePending = false
                releaseEngine()
            }
        } finally {
            engineLock.unlock()
        }
    }

    /** Caller must hold [engineLock]. */
    private fun releaseEngine() {
        try {
            tessApi?.stop()
            tessApi?.recycle()
            tessApi = null
            isInitialized = false
            currentLanguage = ""
        } catch (e: Exception) {
            Timber.e(e, "Error releasing Tesseract")
        }
    }
    
    /**
     * S1711: walk the result at word level and assemble one [OcrTextBlock] per text line, carrying the words
     * that line is made of.
     *
     * The line-level text, box and confidence are read at `RIL_TEXTLINE` exactly as before, so what reaches
     * the caller is unchanged apart from the added words. No second recognition pass is involved: the words
     * are already computed inside the result this walk reads.
     */
    private fun collectLinesWithWords(iterator: ResultIterator): List<OcrTextBlock> {
        val blocks = mutableListOf<OcrTextBlock>()
        val words = mutableListOf<OcrWord>()
        iterator.begin()
        do {
            if (iterator.isAtBeginningOf(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)) {
                words.clear()
            }
            val wordText = iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)
            val wordBox = iterator.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
            if (!wordText.isNullOrBlank() && wordBox != null) {
                val wordConfidence = iterator.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                words.add(OcrWord(wordText.trim(), wordBox, wordConfidence))
            }
            val lineEnds = iterator.isAtFinalElement(
                TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE,
                TessBaseAPI.PageIteratorLevel.RIL_WORD
            )
            if (lineEnds) {
                closeLine(iterator, words, blocks)
            }
        } while (iterator.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
        return blocks
    }

    /** Emit the line the iterator currently sits in, with [words] as the words collected for it. */
    private fun closeLine(
        iterator: ResultIterator,
        words: MutableList<OcrWord>,
        blocks: MutableList<OcrTextBlock>,
    ) {
        val lineText = iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
        val lineBox = iterator.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
        if (!lineText.isNullOrBlank() && lineBox != null) {
            val lineConfidence = iterator.confidence(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
            blocks.add(OcrTextBlock(lineText, lineBox, lineConfidence, words.toList()))
        }
        words.clear()
    }

    /**
     * Filter duplicate and overlapping text blocks.
     * Removes blocks with identical or very similar text that overlap significantly.
     */
    private fun filterDuplicateAndOverlappingBlocks(blocks: List<OcrTextBlock>): List<OcrTextBlock> {
        if (blocks.isEmpty()) return blocks
        
        val result = mutableListOf<OcrTextBlock>()
        val processed = mutableSetOf<Int>()
        
        for (i in blocks.indices) {
            if (i in processed) continue
            
            val block1 = blocks[i]
            var isDuplicate = false
            val text1 = block1.text.trim().replace(WHITESPACE_RUN, " ")

            // Check against already added blocks
            for (existingBlock in result) {
                // Check if text is similar (normalize whitespace for comparison)
                val text2 = existingBlock.text.trim().replace(WHITESPACE_RUN, " ")
                
                // If texts are identical or one contains the other
                val textSimilar = text1 == text2 || 
                                  text1.contains(text2) || 
                                  text2.contains(text1) ||
                                  calculateTextSimilarity(text1, text2) > 0.8f
                
                if (textSimilar) {
                    // Check if bounding boxes overlap significantly
                    val overlap = calculateOverlapPercentage(block1.boundingBox, existingBlock.boundingBox)
                    if (overlap > 0.5f) {
                        // This is a duplicate - keep the one with higher confidence
                        if (block1.confidence > existingBlock.confidence) {
                            // Replace existing with this one
                            result.remove(existingBlock)
                            result.add(block1)
                        }
                        isDuplicate = true
                        break
                    }
                }
            }
            
            if (!isDuplicate) {
                result.add(block1)
            }
            
            processed.add(i)
        }
        
        return result
    }
    
    /**
     * Calculate text similarity using simple character overlap ratio.
     */
    private fun calculateTextSimilarity(text1: String, text2: String): Float {
        if (text1 == text2) return 1f
        if (text1.isEmpty() || text2.isEmpty()) return 0f
        
        val shorter = if (text1.length < text2.length) text1 else text2
        val longer = if (text1.length < text2.length) text2 else text1
        
        var matchCount = 0
        for (char in shorter) {
            if (longer.contains(char, ignoreCase = true)) {
                matchCount++
            }
        }
        
        return matchCount.toFloat() / shorter.length
    }
    
    /**
     * Calculate overlap percentage between two rectangles.
     * Returns value from 0 (no overlap) to 1 (complete overlap).
     */
    private fun calculateOverlapPercentage(rect1: Rect, rect2: Rect): Float {
        if (!Rect.intersects(rect1, rect2)) return 0f
        
        val intersect = Rect(rect1)
        if (!intersect.intersect(rect2)) return 0f
        
        val intersectArea = intersect.width() * intersect.height()
        val rect1Area = rect1.width() * rect1.height()
        val rect2Area = rect2.width() * rect2.height()
        
        // Use the smaller rectangle as reference
        val smallerArea = minOf(rect1Area, rect2Area)
        if (smallerArea == 0) return 0f
        
        return intersectArea.toFloat() / smallerArea
    }
}
