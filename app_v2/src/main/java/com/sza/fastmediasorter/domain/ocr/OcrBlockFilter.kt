package com.sza.fastmediasorter.domain.ocr

/**
 * S1712 / S1717: the single place that decides whether a recognised fragment reaches the overlay, and the
 * single place that can say why one did not.
 *
 * Before S1712 existed the four thresholds lived inside one `filter` lambda and returned a bare
 * boolean, so a discarded fragment left no trace: a page where the engine found nothing and a page
 * where we threw away four correctly read captions looked identical - an empty overlay and "no text
 * found". None of the four numbers could be defended or refuted, because no data about their effect
 * existed (strategic §1).
 *
 * S1717 reformulates translatability by text properties: CJK ideographs/Kana/Hangul bypass the vowel rule
 * and short-length requirement (allowing 1-2 char signs like "出口"), while abjad scripts (Arabic, Hebrew)
 * bypass the vowel requirement. Alphabetic scripts (Latin, Cyrillic, Greek) require at least one vowel
 * when fragment length >= 3.
 *
 * Threshold derivation status (S1717):
 * - [DERIVED] MIN_CONFIDENCE = 45f (`ocr-overlay-accuracy.md` section 21: bracketed between bulk
 *   artwork/icon noise <= 44.26 and clean UI/comic real lines >= 46.0..49.95 across PSM 6 and 11).
 * - [INHERITED] MIN_TEXT_LENGTH = 3 (for non-CJK text; CJK text allows min 1 char).
 * - [INHERITED] MAX_SPECIAL_TO_LETTER_RATIO = 0.5f (used as ratio bound in translatability check).
 * - [DERIVED] MIN_BOX_HEIGHT_RATIO = 0.5f (`ocr-overlay-accuracy.md` section 20: bracketed between
 *   highest sub-text noise 0.4737 and lowest corpus real line 0.6875).
 * - [POLICY] MIN_BOX_WIDTH_RATIO = 0.5f, MIN_ABSOLUTE_BOX_WIDTH = 6, MIN_ABSOLUTE_BOX_HEIGHT = 6,
 *   MIN_LINES_FOR_MEDIAN = 3 (`OCR-OVERLAY` Amendment 1.2, `ocr-overlay-accuracy.md` section 20).
 */
object OcrBlockFilter {

    /** [DERIVED] Minimum engine confidence, in percent, for a fragment to be shown. */
    const val MIN_CONFIDENCE = 45f

    /** [INHERITED] Minimum trimmed text length for alphabetic text; CJK text allows single/double chars. */
    const val MIN_TEXT_LENGTH = 3

    /** [INHERITED] Maximum ratio of punctuation-like characters to letters/ideographs. */
    const val MAX_SPECIAL_TO_LETTER_RATIO = 0.5f

    /** [POLICY] Minimum bounding-box width as a fraction of the scene's median line height. */
    const val MIN_BOX_WIDTH_RATIO = 0.5f

    /** [DERIVED] Minimum bounding-box height as a fraction of the scene's median line height. */
    const val MIN_BOX_HEIGHT_RATIO = 0.5f

    /** [POLICY] Absolute minimum bounding-box width in pixels (legibility floor). */
    const val MIN_ABSOLUTE_BOX_WIDTH = 6

    /** [POLICY] Absolute minimum bounding-box height in pixels (legibility floor). */
    const val MIN_ABSOLUTE_BOX_HEIGHT = 6

    /** [POLICY] Minimum number of valid text blocks required before computing a scene median. */
    const val MIN_LINES_FOR_MEDIAN = 3

    private const val MEDIAN_PAIR_DIVISOR = 2f

    private val VOWELS = setOf(
        'a', 'e', 'i', 'o', 'u', 'y',
        'а', 'е', 'ё', 'и', 'о', 'у', 'ы', 'э', 'ю', 'я',
        'α', 'ε', 'η', 'ι', 'ο', 'υ', 'ω'
    )

    /**
     * Which condition a fragment failed, or [ACCEPTED] when it passed all four.
     *
     * A named condition rather than a bare "rejected" is strategic §11 criterion 2: the record has to
     * say which threshold to argue with.
     */
    enum class Verdict {
        ACCEPTED,
        LOW_CONFIDENCE,
        TEXT_TOO_SHORT,
        TOO_MANY_SPECIAL_CHARS,
        BOX_TOO_SMALL,
    }

    /**
     * True when [block] passes confidence, length, and translatability checks, independent of box size.
     *
     * Used to exclude raw artwork noise before computing the scene's median line height.
     */
    fun passesTextAndConfidence(block: OcrTextBlock): Boolean = nonBoxRejection(block) == null

    /**
     * Median text height across [blocks] that pass non-box checks, measured with
     * [OcrLineGeometry.typeSizePx] so icons or stray punctuation inside a PSM 6 line do not inflate
     * the scene reference. Returns null when fewer than [MIN_LINES_FOR_MEDIAN] positive heights remain.
     */
    fun sceneMedianHeightPx(blocks: List<OcrTextBlock>): Float? {
        val heights = blocks
            .asSequence()
            .filter(::passesTextAndConfidence)
            .map { OcrLineGeometry.typeSizePx(it) }
            .filter { it > 0 }
            .sorted()
            .toList()
        if (heights.size < MIN_LINES_FOR_MEDIAN) {
            return null
        }
        val mid = heights.size / 2
        return if (heights.size % 2 == 1) {
            heights[mid].toFloat()
        } else {
            (heights[mid - 1] + heights[mid]) / MEDIAN_PAIR_DIVISOR
        }
    }

    /** Effective minimum width in pixels for [sceneMedianHeightPx], clamped at [MIN_ABSOLUTE_BOX_WIDTH]. */
    fun effectiveMinWidthPx(sceneMedianHeightPx: Float?): Float {
        val relative = if (sceneMedianHeightPx != null && sceneMedianHeightPx > 0f) {
            sceneMedianHeightPx * MIN_BOX_WIDTH_RATIO
        } else {
            0f
        }
        return maxOf(MIN_ABSOLUTE_BOX_WIDTH.toFloat(), relative)
    }

    /** Effective minimum height in pixels for [sceneMedianHeightPx], clamped at [MIN_ABSOLUTE_BOX_HEIGHT]. */
    fun effectiveMinHeightPx(sceneMedianHeightPx: Float?): Float {
        val relative = if (sceneMedianHeightPx != null && sceneMedianHeightPx > 0f) {
            sceneMedianHeightPx * MIN_BOX_HEIGHT_RATIO
        } else {
            0f
        }
        return maxOf(MIN_ABSOLUTE_BOX_HEIGHT.toFloat(), relative)
    }

    /**
     * Evaluates [block] against the four thresholds, in the order they were applied before this
     * function existed - the order decides which reason a fragment failing several of them reports.
     */
    fun evaluate(block: OcrTextBlock, sceneMedianHeightPx: Float? = null): Verdict {
        nonBoxRejection(block)?.let { return it }
        val minWidth = effectiveMinWidthPx(sceneMedianHeightPx)
        val minHeight = effectiveMinHeightPx(sceneMedianHeightPx)
        return when {
            block.boundingBox.width() < minWidth -> Verdict.BOX_TOO_SMALL
            block.boundingBox.height() < minHeight -> Verdict.BOX_TOO_SMALL
            else -> Verdict.ACCEPTED
        }
    }

    /** True when the fragment reaches translation and the overlay. */
    fun isAccepted(block: OcrTextBlock, sceneMedianHeightPx: Float? = null): Boolean =
        evaluate(block, sceneMedianHeightPx) == Verdict.ACCEPTED

    private fun nonBoxRejection(block: OcrTextBlock): Verdict? = when {
        block.confidence < MIN_CONFIDENCE -> Verdict.LOW_CONFIDENCE
        isTextTooShort(block.text) -> Verdict.TEXT_TOO_SHORT
        !isTranslatableText(block.text) -> Verdict.TOO_MANY_SPECIAL_CHARS
        else -> null
    }

    /**
     * Short text check: CJK/ideographic text allows single and double character fragments (e.g. "出口"),
     * while alphabetic text requires at least [MIN_TEXT_LENGTH] (3) trimmed characters.
     */
    private fun isTextTooShort(text: String): Boolean {
        val trimmed = text.trim()
        val hasCjk = containsCjkOrIdeographic(trimmed)
        return when {
            trimmed.isEmpty() -> true
            hasCjk -> false
            else -> trimmed.length < MIN_TEXT_LENGTH
        }
    }

    /**
     * Reformulated translatability check (S1717):
     * 1. Checks text contains letters/ideographs and special ratio <= [MAX_SPECIAL_TO_LETTER_RATIO].
     * 2. Bypasses vowel rule for CJK/ideographic scripts and abjad scripts (Arabic, Hebrew).
     * 3. Enforces vowel requirement for alphabetic scripts (Latin, Cyrillic, Greek).
     */
    private fun isTranslatableText(text: String): Boolean {
        var letterOrIdeographCount = 0
        var specialCount = 0
        var cjkCount = 0
        var abjadCount = 0
        var vowelCount = 0

        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)

            if (isCjkOrIdeographic(cp)) {
                cjkCount++
                letterOrIdeographCount++
            } else if (Character.isLetter(cp)) {
                letterOrIdeographCount++
                if (isAbjadScript(cp)) {
                    abjadCount++
                } else if (text[i].lowercaseChar() in VOWELS) {
                    vowelCount++
                }
            } else if (!Character.isDigit(cp) && !Character.isWhitespace(cp)) {
                specialCount++
            }
            i += charCount
        }

        val ratio = if (letterOrIdeographCount > 0) specialCount.toFloat() / letterOrIdeographCount else Float.MAX_VALUE
        val validRatio = letterOrIdeographCount > 0 && ratio <= MAX_SPECIAL_TO_LETTER_RATIO
        val validVowelRule = cjkCount > 0 || abjadCount > 0 || vowelCount > 0

        return validRatio && validVowelRule
    }

    private fun containsCjkOrIdeographic(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isCjkOrIdeographic(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun isCjkOrIdeographic(codePoint: Int): Boolean {
        if (Character.isIdeographic(codePoint)) return true
        val block = Character.UnicodeBlock.of(codePoint)
        return block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
            block == Character.UnicodeBlock.HANGUL_JAMO ||
            block == Character.UnicodeBlock.HANGUL_COMPATIBILITY_JAMO
    }

    private fun isAbjadScript(codePoint: Int): Boolean {
        val block = Character.UnicodeBlock.of(codePoint)
        return block == Character.UnicodeBlock.ARABIC ||
            block == Character.UnicodeBlock.ARABIC_SUPPLEMENT ||
            block == Character.UnicodeBlock.HEBREW
    }
}
