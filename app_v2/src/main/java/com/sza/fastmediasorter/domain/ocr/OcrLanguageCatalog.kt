package com.sza.fastmediasorter.domain.ocr

import java.util.Locale

/** Model quality tier of one OCR language: FAST is the small default, BEST the larger accurate one. */
enum class OcrModelTier { FAST, BEST }

/** One downloadable model file, pinned to a published tag and verified by its SHA-256 before use. */
data class OcrModelArtifact(
    val tier: OcrModelTier,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
)

/**
 * One offered OCR language. [tag] is the canonical BCP 47 identity (`OCR-OVERLAY` 1.5 F112 rule 2); the engine
 * codes are mappings of it, never identities of their own.
 */
data class OcrLanguage(
    val tag: String,
    val tesseractCode: String,
    val mlKitCode: String,
    val artifacts: List<OcrModelArtifact>,
) {
    fun artifact(tier: OcrModelTier): OcrModelArtifact? = artifacts.firstOrNull { it.tier == tier }
}

/**
 * The only source of OCR language identity and model provenance (`OCR-OVERLAY` 1.5 section B). A code missing
 * here is unsupported: callers report it instead of substituting English.
 *
 * Model licence: Apache-2.0 for every `tessdata_fast` and `tessdata_best` artifact at upstream tag `4.1.0`
 * (downloaded unmodified directly from GitHub on user request; not bundled or rehosted). The model licence is
 * independent of the `Tesseract4Android` runtime licence (Apache-2.0; bundles Tesseract Apache-2.0 and
 * Leptonica BSD-2-Clause). Public and in-app notices are generated from `scripts/docs/oss-licenses.psd1`.
 */
object OcrLanguageCatalog {

    // Tags, not branches: a branch URL lets the bytes change under a pinned digest.
    private const val FAST_BASE = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/4.1.0/"
    private const val BEST_BASE = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_best/4.1.0/"

    private const val ENG_FAST_SIZE = 4_113_088L
    private const val RUS_FAST_SIZE = 3_861_738L
    private const val UKR_FAST_SIZE = 3_825_102L
    private const val BUL_FAST_SIZE = 1_675_212L
    private const val BEL_FAST_SIZE = 3_692_098L
    private const val RUS_BEST_SIZE = 15_301_764L
    private const val UKR_BEST_SIZE = 10_859_081L

    val languages: List<OcrLanguage> = listOf(
        language(
            "en",
            "eng",
            "en",
            fast("eng", "7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2", ENG_FAST_SIZE),
        ),
        language(
            "ru",
            "rus",
            "ru",
            fast("rus", "e16e5e036cce1d9ec2b00063cf8b54472625b9e14d893a169e2b0dedeb4df225", RUS_FAST_SIZE),
            best("rus", "b617eb6830ffabaaa795dd87ea7fd251adfe9cf0efe05eb9a2e8128b7728d6b6", RUS_BEST_SIZE),
        ),
        language(
            "uk",
            "ukr",
            "uk",
            fast("ukr", "d59e53e2bded32f4445f124b4b00240fcac7e8044c003ab822ccb94f0b3db59b", UKR_FAST_SIZE),
            best("ukr", "1277f6e3b6f707063a92d40e7678e7f57154e8414e328e340be9ee9275eea9c8", UKR_BEST_SIZE),
        ),
        language(
            "bg",
            "bul",
            "bg",
            fast("bul", "aebc9b0fcc8cfaf8a9f38a02bb7b85052bd850744696a2c11cf0081820e5b21e", BUL_FAST_SIZE),
        ),
        language(
            "be",
            "bel",
            "be",
            fast("bel", "9c6668a0b202f3dcfe074b64620d108e1902ca7498a40b5a11b4a3da6112d58f", BEL_FAST_SIZE),
        ),
    )

    fun byTag(tag: String): OcrLanguage? = languages.firstOrNull { it.tag.equals(tag, ignoreCase = true) }

    fun byMlKitCode(code: String): OcrLanguage? = languages.firstOrNull { it.mlKitCode.equals(code, ignoreCase = true) }

    fun byTesseractCode(code: String): OcrLanguage? =
        languages.firstOrNull { it.tesseractCode.equals(code, ignoreCase = true) }

    fun artifact(tesseractCode: String, tier: OcrModelTier): OcrModelArtifact? =
        byTesseractCode(tesseractCode)?.artifact(tier)

    /** Language name in [interfaceLocale], capitalised as a list label. */
    fun displayName(tag: String, interfaceLocale: Locale): String =
        Locale.forLanguageTag(tag).getDisplayLanguage(interfaceLocale)
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(interfaceLocale) else it.toString() }

    private fun language(tag: String, tesseract: String, mlKit: String, vararg artifacts: OcrModelArtifact) =
        OcrLanguage(tag, tesseract, mlKit, artifacts.toList())

    private fun fast(code: String, sha256: String, size: Long) =
        OcrModelArtifact(OcrModelTier.FAST, "$FAST_BASE$code.traineddata", sha256, size)

    private fun best(code: String, sha256: String, size: Long) =
        OcrModelArtifact(OcrModelTier.BEST, "$BEST_BASE$code.traineddata", sha256, size)
}
