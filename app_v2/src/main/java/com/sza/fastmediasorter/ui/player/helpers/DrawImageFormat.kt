package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Bitmap
import android.os.Build

/**
 * S5124: the formats the draw editor can encode. A file keeps its name only when the written bytes match
 * its extension; any other name becomes a PNG one.
 */
enum class DrawImageFormat(val extension: String, val mimeType: String) {
    JPEG("jpg", "image/jpeg"),
    PNG("png", "image/png"),
    WEBP("webp", "image/webp"),
    ;

    val compressFormat: Bitmap.CompressFormat
        get() = when (this) {
            JPEG -> Bitmap.CompressFormat.JPEG
            PNG -> Bitmap.CompressFormat.PNG
            WEBP -> webpFormat()
        }

    data class Target(val fileName: String, val format: DrawImageFormat)

    companion object {
        /** The format [fileName]'s extension names, or null when the editor cannot encode it. */
        fun of(fileName: String): DrawImageFormat? = when (fileName.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> JPEG
            "png" -> PNG
            "webp" -> WEBP
            else -> null
        }

        /** [fileName] as the editor may write it: kept when encodable, otherwise renamed to PNG. */
        fun targetFor(fileName: String): Target {
            val known = of(fileName)
            if (known != null) return Target(fileName, known)
            val dot = fileName.lastIndexOf('.')
            val stem = if (dot > 0) fileName.substring(0, dot) else fileName
            return Target("$stem.${PNG.extension}", PNG)
        }

        private fun webpFormat(): Bitmap.CompressFormat =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
    }
}
