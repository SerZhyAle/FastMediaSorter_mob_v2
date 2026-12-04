package com.sza.fastmediasorter.domain.text

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.charset.Charset

/**
 * Tells text from binary data by the share of characters no reader can use after decoding the first
 * bytes with the chosen charset - the rule the watch document reader applies.
 */
object BinaryContentDetector {
    const val PROBE_BYTES = 64 * 1024
    private const val MAX_UNUSABLE_RATIO = 0.05
    private const val REPLACEMENT_CHAR = '�'

    // Form feed and escape sit in ordinary text: page breaks and coloured terminal logs.
    private const val READABLE_CONTROLS = "\t\n\r\u000C\u001B"

    /** Judges the head of [file]. */
    @Throws(IOException::class)
    fun isBinaryFile(file: File, charset: Charset): Boolean {
        val probe = ByteArray(minOf(PROBE_BYTES.toLong(), file.length()).toInt())
        DataInputStream(file.inputStream()).use { it.readFully(probe) }
        return isBinary(probe, charset)
    }

    fun isBinary(probe: ByteArray, charset: Charset): Boolean {
        val text = String(probe, charset)
        return text.count(::isUnusable) > text.length * MAX_UNUSABLE_RATIO
    }

    private fun isUnusable(character: Char): Boolean =
        character == REPLACEMENT_CHAR || (character.isISOControl() && character !in READABLE_CONTROLS)
}
