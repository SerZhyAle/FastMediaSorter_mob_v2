package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.graphics.Bitmap
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.data.delivery.DeliveredNativeLibraryIncompatibleException
import com.sza.fastmediasorter.data.delivery.DeliveredNativeLibraryLoader
import com.sza.fastmediasorter.data.delivery.DeliveredPayloadCorruptException
import com.sza.fastmediasorter.domain.delivery.DeliverableCapabilityRepository
import com.sza.fastmediasorter.domain.delivery.DeliverableSet
import com.sza.fastmediasorter.domain.ocr.OcrBlockFilter
import com.sza.fastmediasorter.domain.ocr.OcrDiscardRecorder
import com.sza.fastmediasorter.domain.ocr.OcrLanguageCatalog
import com.sza.fastmediasorter.domain.ocr.OcrLanguageGuard
import com.sza.fastmediasorter.domain.ocr.OcrLineGap
import com.sza.fastmediasorter.domain.ocr.OcrLineGeometry
import com.sza.fastmediasorter.domain.ocr.OcrLineSplitter
import com.sza.fastmediasorter.domain.ocr.OcrTextBlock
import com.sza.fastmediasorter.domain.ocr.OfflineOcrEngineProvider
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * OCR/recognition backend split out of [TranslationManager] (S0386 Phase 01). Owns the offline
 * OCR engine via [OfflineOcrEngineProvider] (Tesseract; PaddleOCR withdrawn in S1703).
 * ML Kit Text-Recognition is removed (S0386 Phase 05).
 */
class RecognitionBackend(
    private val context: Context,
    private val callback: TranslationManager.TranslationCallback,
    private val settingsRepository: SettingsRepository,
    private val offlineOcrEngineProvider: OfflineOcrEngineProvider,
    private val translation: TextTranslationFacade,
    private val capabilityRepository: DeliverableCapabilityRepository,
    private val libraryLoader: DeliveredNativeLibraryLoader,
    private val statsSink: StatsSink,
    // S3446: on in every build - `OCR-OVERLAY` rule 12 wants the record where bug reports come from, and a
    // switch would have to be flipped before the bug. Only its text-free lines reach the log.
    private val discardRecorder: OcrDiscardRecorder = OcrDiscardRecorder().apply { setEnabled(true) },
) : TextRecognitionFacade {

    // Languages that use Cyrillic script.
    private val cyrillicLanguages = setOf("ru", "uk", "bg", "be", "mk")

    private fun ocrEnginesInstalled(): Boolean =
        capabilityRepository.isInstalledBlocking(DeliverableSet.OCR_ENGINES)

    /**
     * True when the last [recognizeAndTranslateBlocks] withheld its overlay under `OCR-OVERLAY` rule 10, so a
     * caller does not overwrite the refusal message with a generic "no text found".
     */
    var lastBlocksRefusedForLanguage: Boolean = false
        private set

    /**
     * True when the last recognition call returned nothing and already told the user why (missing engine,
     * missing or unsupported language pack, rule 10 refusal), so a caller does not add "no text found".
     */
    override var lastFailureExplained: Boolean = false
        private set

    // `OCR-OVERLAY` 1.5 F112 rule 2: an unknown language is reported, never silently read as English.
    private fun tesseractCodeFor(mlKitLang: String): String? = OcrLanguageCatalog.byMlKitCode(mlKitLang)?.tesseractCode

    private fun explainFailure(message: String) {
        lastFailureExplained = true
        callback.showError(message)
    }

    private fun explainExtensionsFailure(message: String) {
        lastFailureExplained = true
        callback.showExtensionsRequiredError(message)
    }

    private fun explainUnsupported(mlKitLang: String) {
        Timber.i("OCR language %s has no recognition pack", mlKitLang)
        explainFailure(context.getString(R.string.ocr_language_unsupported))
    }

    private fun explainEngineMissing() {
        explainExtensionsFailure(context.getString(R.string.ocr_engine_missing))
    }

    // Same constructor the engine uses; validation stamps live in shared preferences, so both see one state.
    private val modelManager by lazy { TesseractModelManager(context.applicationContext) }

    /** Reports a supported language whose model is not on the device; true when it did. */
    private suspend fun explainIfPackMissing(tessLang: String, mlKitLang: String): Boolean {
        val ready = withContext(Dispatchers.IO) { modelManager.isAnyTierInstalled(tessLang) }
        if (ready) return false
        val name = OcrLanguageCatalog.displayName(mlKitLang, context.resources.configuration.locales[0])
        explainExtensionsFailure(context.getString(R.string.ocr_language_pack_missing, name))
        return true
    }

    private fun cleanOcrText(text: String): String = TranslationTextUtils.cleanOcrText(text)

    override suspend fun extractTextOnly(
        bitmap: Bitmap,
        sourceLang: String
    ): String? {
        try {
            val extractedText = recognizeText(bitmap, sourceLang)
            if (extractedText.isNullOrBlank()) {
                Timber.d("No text detected in image")
                return null
            }
            Timber.d("Extracted text, total ${extractedText.length} characters")
            return extractedText
        } catch (e: Exception) {
            e.errorUnlessCancellation("OCR extraction error")
            callback.showError(context.getString(R.string.ocr_error))
            return null
        }
    }

    /**
     * Shared gate in front of every recognition call: engine installed and loadable, language supported, pack
     * on the device. Returns the Tesseract code to recognise in, or null after telling the user why not.
     */
    private suspend fun prepareRecognition(mlKitLang: String, purpose: String): String? {
        lastFailureExplained = false
        val tessLang = tesseractCodeFor(mlKitLang)
        val ready = when {
            !ocrEnginesInstalled() -> {
                Timber.i("OCR engines not installed - %s unavailable", purpose)
                explainEngineMissing()
                false
            }
            !loadEngineLibraries(purpose) -> false
            tessLang == null -> {
                explainUnsupported(mlKitLang)
                false
            }
            else -> !explainIfPackMissing(tessLang, mlKitLang)
        }
        return if (ready) tessLang else null
    }

    private fun loadEngineLibraries(purpose: String): Boolean = try {
        libraryLoader.load(DeliverableSet.OCR_ENGINES)
        true
    } catch (e: DeliveredPayloadCorruptException) {
        if (e.reason.contains("payload file missing")) {
            // S1703: a partial OCR payload now means Tesseract's own members (.so plus
            // .traineddata) are incomplete on disk. Whatever loaded before the first missing
            // file was injected already; the loader enqueued async uninstall of the partial
            // set and the re-download prompt fires on the next enable-time check via
            // DeliveryEnableInterceptor - so this operation proceeds with the loaded engine.
            Timber.i("OCR engines payload partially missing; proceeding with the loaded engine for %s", purpose)
            true
        } else {
            Timber.e(e, "Failed to load OCR engines native libraries")
            explainExtensionsFailure(context.getString(R.string.ocr_engines_damaged))
            false
        }
    } catch (e: DeliveredNativeLibraryIncompatibleException) {
        Timber.i(e, "OCR engines not loadable on this device - %s unavailable", purpose)
        explainEngineMissing()
        false
    } catch (e: Exception) {
        e.errorUnlessCancellation("Failed to load OCR engines native libraries")
        explainFailure(context.getString(R.string.ocr_error))
        false
    }

    override suspend fun recognizeText(bitmap: Bitmap, sourceLangCode: String): String? {
        val tessLang = prepareRecognition(sourceLangCode, "recognition") ?: return null
        val settings = settingsRepository.getSettings().first()
        val ocrEngine = offlineOcrEngineProvider.engineFor(settings, sourceLangCode)
        Timber.d(
            "TranslationManager.recognizeText: Trying offline OCR engine=${settings.ocrEngineType} for $sourceLangCode"
        )
        val ocrResult = offlineOcrEngineProvider.recognizeTextWithFallback(
            settings,
            bitmap,
            sourceLangCode,
            tessLang,
            ocrEngine
        )
        if (!ocrResult.isNullOrBlank()) {
            val cleanedText = cleanOcrText(ocrResult)
            statsSink.record(StatsEvent.OcrScan)
            return cleanedText
        }
        return null
    }

    override suspend fun recognizeTextLines(bitmap: Bitmap, sourceLangCode: String): List<OcrTextBlock>? = try {
        prepareRecognition(sourceLangCode, "line recognition")?.let { tessLang ->
            readLines(bitmap, sourceLangCode, tessLang)
        }
    } catch (e: Exception) {
        e.errorUnlessCancellation("OCR line recognition error")
        explainFailure(context.getString(R.string.ocr_error))
        null
    }

    private suspend fun readLines(bitmap: Bitmap, sourceLangCode: String, tessLang: String): List<OcrTextBlock>? {
        val settings = settingsRepository.getSettings().first()
        val ocrEngine = offlineOcrEngineProvider.engineFor(settings, sourceLangCode)
        val lines = offlineOcrEngineProvider.recognizeTextBlocksWithFallback(
            settings,
            bitmap,
            sourceLangCode,
            tessLang,
            ocrEngine
        )
        if (!lines.isNullOrEmpty()) statsSink.record(StatsEvent.OcrScan)
        return lines
    }

    suspend fun recognizeAndTranslateBlocks(
        bitmap: Bitmap,
        sourceLang: String,
        targetLang: String,
        ocrLang: String = sourceLang
    ): List<TranslationManager.TranslatedTextBlock>? {
        val tessLang = prepareRecognition(ocrLang, "block recognition") ?: return null
        val settings = settingsRepository.getSettings().first()
        val ocrEngine = offlineOcrEngineProvider.engineFor(settings, ocrLang)
        val ocrBlocks = offlineOcrEngineProvider.recognizeTextBlocksWithFallback(
            settings,
            bitmap,
            ocrLang,
            tessLang,
            ocrEngine
        )

        lastBlocksRefusedForLanguage = false
        var result: List<TranslationManager.TranslatedTextBlock>? = null
        if (ocrBlocks.isNullOrEmpty()) {
            discardRecorder.beginRun()
            Timber.i("OCR discard record: %s", discardRecorder.summaryLine(readCount = 0))
        } else {
            val languageAssumed = settings.effectiveOcrLanguage().equals("auto", ignoreCase = true)
            val filteredBlocks = acceptedBlocks(ocrBlocks, languageAssumed)

            val translatedBlocks = mutableListOf<TranslationManager.TranslatedTextBlock>()
            for (block in filteredBlocks) {
                val translatedText = translation.translate(block.text, sourceLang, targetLang)
                if (translatedText != null) {
                    translatedBlocks.add(
                        TranslationManager.TranslatedTextBlock(
                            originalText = block.text,
                            translatedText = translatedText,
                            // S1711: the box drops the artifact words and the type size comes from the
                            // median of the real ones - both together, because fixing either alone was
                            // measured to make the overlay worse.
                            boundingBox = OcrLineGeometry.tightenedBounds(block),
                            confidence = block.confidence,
                            typeSizePx = OcrLineGeometry.typeSizePx(block)
                        )
                    )
                }
            }
            if (translatedBlocks.isNotEmpty()) {
                statsSink.record(StatsEvent.OcrScan)
                result = translatedBlocks
            }
        }
        return result
    }

    /**
     * The blocks that reach translation, or none when `OCR-OVERLAY` rule 10 withholds the whole overlay.
     */
    private fun acceptedBlocks(ocrBlocks: List<OcrTextBlock>, languageAssumed: Boolean): List<OcrTextBlock> {
        // S1712: the four thresholds live in OcrBlockFilter now, so the reason a fragment was
        // dropped survives the decision instead of collapsing into a boolean. The recorder reads that
        // same verdict - one function, two readers - and stays silent while its channel is off.
        discardRecorder.beginRun()
        logLineGaps(ocrBlocks)
        val kept = mutableListOf<OcrTextBlock>()
        val refusedTexts = mutableListOf<String>()
        // S3039: cut before the filter so every piece is judged on its own - a junk glyph cut off a real line
        // fails the filter instead of stretching that line's plate across the artwork.
        val pieces = OcrLineSplitter.split(ocrBlocks)
        val sceneMedianHeightPx = OcrBlockFilter.sceneMedianHeightPx(pieces)
        pieces.forEach { block ->
            val verdict = OcrBlockFilter.evaluate(block, sceneMedianHeightPx)
            discardRecorder.record(block, verdict)
            if (verdict == OcrBlockFilter.Verdict.ACCEPTED) kept.add(block) else refusedTexts.add(block.text)
        }
        Timber.i("OCR discard record: %s", discardRecorder.summaryLine(readCount = pieces.size))
        discardRecorder.lastRun.forEach { Timber.i("OCR discarded: %s", it.toLogLine()) }
        if (!OcrLanguageGuard.shouldRefuse(languageAssumed, kept.map { it.text }, refusedTexts)) {
            return kept
        }
        // Counts only: the refused text is the user's picture content and never reaches a permanent log.
        Timber.i("OCR overlay withheld: assumed language, kept=%d refused=%d fragments", kept.size, refusedTexts.size)
        lastBlocksRefusedForLanguage = true
        lastFailureExplained = true
        callback.showError(context.getString(R.string.ocr_language_assumed_unreadable))
        return emptyList()
    }

    /**
     * One line per multi-word recogniser line, before any filter: the device dump the stitched-line cut threshold
     * is bracketed from. Geometry and confidence only - recognised text is the user's picture content and never
     * reaches a permanent log.
     */
    private fun logLineGaps(blocks: List<OcrTextBlock>) {
        blocks.forEach { block ->
            val gap = OcrLineGap.measure(block) ?: return@forEach
            Timber.i(
                "OCR line gap: ratio=%.2f gap=%d median=%d words=%d conf=%.1f",
                gap.ratio,
                gap.maxGapPx,
                gap.medianWordHeightPx,
                block.words?.size ?: 0,
                block.confidence
            )
        }
    }

    override suspend fun recognizeTextBlocksForSelection(bitmap: Bitmap): List<TranslationManager.TranslatedTextBlock>? {
        if (!ocrEnginesInstalled()) {
            Timber.i("OCR engines not installed - selection recognition unavailable")
            return null
        }

        try {
            libraryLoader.load(DeliverableSet.OCR_ENGINES)
        } catch (e: DeliveredPayloadCorruptException) {
            if (e.reason.contains("payload file missing")) {
                // S1703: partial payload = incomplete Tesseract member set; proceed as above.
                Timber.i("OCR engines payload partially missing; proceeding with the loaded engine for word selection")
            } else {
                Timber.e(e, "Failed to load OCR engines native libraries")
                return null
            }
        } catch (e: DeliveredNativeLibraryIncompatibleException) {
            Timber.i("OCR engines not loadable on this device - selection recognition unavailable")
            return null
        } catch (e: Exception) {
            e.errorUnlessCancellation("Failed to load OCR engines native libraries")
            return null
        }

        val settings = settingsRepository.getSettings().first()
        val tessLang = "eng"
        val ocrEngine = offlineOcrEngineProvider.engineFor(settings, "en")
        val ocrBlocks = ocrEngine.recognizeTextBlocks(bitmap, tessLang) ?: return null

        val words = mutableListOf<TranslationManager.TranslatedTextBlock>()
        for (block in ocrBlocks) {
            words.add(
                TranslationManager.TranslatedTextBlock(
                    originalText = block.text,
                    translatedText = "",
                    boundingBox = OcrLineGeometry.tightenedBounds(block),
                    confidence = block.confidence,
                    typeSizePx = OcrLineGeometry.typeSizePx(block)
                )
            )
        }
        return words.ifEmpty { null }
    }

    override fun release() {
        offlineOcrEngineProvider.release()
    }
}
