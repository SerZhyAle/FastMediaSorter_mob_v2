package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Bitmap
import com.sza.fastmediasorter.domain.ocr.OcrTextBlock

/**
 * OCR/recognition surface split out of [TranslationManager] (S0386 Phase 01).
 *
 * Owns the offline OCR engine (Tesseract; PaddleOCR withdrawn in S1703); no translation.
 * Enables delivering the OCR engines independently of the translation engine
 * (strategic spec §5.4 Set B vs Set A).
 *
 * S1667: until 2026-08-14 this type spelled "Recognition" with an extra syllable, a word English does
 * not have. The spell checker could only be kept quiet by allow-listing that spelling, which would then
 * have masked the same slip anywhere else in the tree. The type name is not persisted - no setting key,
 * no database name, no serialized field carries it - so the rename touched source only.
 */
interface TextRecognitionFacade {

    /** True when the last recognition returned nothing and already told the user why; callers skip "no text found". */
    val lastFailureExplained: Boolean get() = false

    suspend fun extractTextOnly(bitmap: Bitmap, sourceLang: String = "en"): String?

    suspend fun recognizeText(bitmap: Bitmap, sourceLangCode: String = "auto"): String?

    suspend fun recognizeTextBlocksForSelection(bitmap: Bitmap): List<TranslationManager.TranslatedTextBlock>?

    /** Recognised lines with their word boxes; null when recognition could not run, after telling the user why. */
    suspend fun recognizeTextLines(bitmap: Bitmap, sourceLangCode: String): List<OcrTextBlock>?

    fun release()
}
