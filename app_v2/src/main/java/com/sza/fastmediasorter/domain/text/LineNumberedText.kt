package com.sza.fastmediasorter.domain.text

/**
 * A page rendered with a line-number gutter, plus the way back: [displayedOffset] turns an offset in
 * the source page into the offset of the same character in [display].
 */
class LineNumberedText private constructor(
    val display: String,
    private val sourceStarts: IntArray,
    private val lineLengths: IntArray,
    private val displayStarts: IntArray,
) {
    fun displayedOffset(sourceOffset: Int): Int {
        val found = sourceStarts.binarySearch(sourceOffset)
        // A miss encodes the insertion point; the line holding the offset is the one before it.
        val line = if (found >= 0) found else -found - 2
        val column = (sourceOffset - sourceStarts[line]).coerceIn(0, lineLengths[line])
        return displayStarts[line] + column
    }

    companion object {
        private const val SEPARATOR = " │ "
        private val LINE_BREAK = Regex("\r\n|\n|\r")

        fun of(text: String, startLineNumber: Int): LineNumberedText {
            val breaks = LINE_BREAK.findAll(text).map { it.range }.toList()
            val count = breaks.size + 1
            val sourceStarts = IntArray(count)
            val lengths = IntArray(count)
            val displayStarts = IntArray(count)
            val width = (startLineNumber + count - 1).toString().length
            val display = StringBuilder()
            for (line in 0 until count) {
                val start = if (line == 0) 0 else breaks[line - 1].last + 1
                val end = if (line < breaks.size) breaks[line].first else text.length
                if (line > 0) display.append('\n')
                display.append((startLineNumber + line).toString().padStart(width, ' ')).append(SEPARATOR)
                sourceStarts[line] = start
                lengths[line] = end - start
                displayStarts[line] = display.length
                display.append(text, start, end)
            }
            return LineNumberedText(display.toString(), sourceStarts, lengths, displayStarts)
        }
    }
}
