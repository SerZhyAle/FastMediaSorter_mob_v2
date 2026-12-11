package com.sza.fastmediasorter.core.format

/**
 * S5410: keeps mixed-direction text in logical order. The Unicode bidi algorithm moves neutral
 * separators around right-to-left letters and Arabic digits, so such fragments need explicit isolation.
 *
 * Every function returns purely left-to-right input unchanged, so no invisible control character
 * reaches a string that never had the problem.
 */
object BidiText {

    private const val LEFT_TO_RIGHT_MARK = '\u200E'
    private const val LEFT_TO_RIGHT_OVERRIDE = '\u202D'
    private const val POP_OVERRIDE = '\u202C'
    private const val LEFT_TO_RIGHT_ISOLATE = '\u2066'
    private const val FIRST_STRONG_ISOLATE = '\u2068'
    private const val POP_ISOLATE = '\u2069'
    private const val SEGMENT_SEPARATOR = " • "

    /**
     * A name with right-to-left letters, laid out left-to-right with its stem isolated, so the
     * extension stays at the end.
     */
    fun isolateFileName(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || !name.any(::isRtlLetter)) return name
        val stem = name.substring(0, dot)
        return "$LEFT_TO_RIGHT_MARK$FIRST_STRONG_ISOLATE$stem$POP_ISOLATE${name.substring(dot)}"
    }

    /**
     * Holds a numeric date or time written with Arabic digits in logical order: the separators between
     * such digits otherwise swap year with day and date with time.
     */
    fun forceLtrNumbers(text: String): String =
        if (text.any(::isArabicNumber)) {
            "$LEFT_TO_RIGHT_ISOLATE$LEFT_TO_RIGHT_OVERRIDE$text$POP_OVERRIDE$POP_ISOLATE"
        } else {
            text
        }

    /** Joins info-line segments, isolating each one so it cannot reorder its neighbours. */
    fun joinSegments(segments: List<String>): String {
        val mixed = segments.any { segment -> segment.any { isRtlLetter(it) || isArabicNumber(it) } }
        if (!mixed) return segments.joinToString(SEGMENT_SEPARATOR)
        return segments.joinToString(SEGMENT_SEPARATOR) { "$FIRST_STRONG_ISOLATE$it$POP_ISOLATE" }
    }

    private fun isRtlLetter(char: Char): Boolean {
        val direction = Character.getDirectionality(char)
        return direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
            direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
    }

    private fun isArabicNumber(char: Char): Boolean =
        Character.getDirectionality(char) == Character.DIRECTIONALITY_ARABIC_NUMBER
}
