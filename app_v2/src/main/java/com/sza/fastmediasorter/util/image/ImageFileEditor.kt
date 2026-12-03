package com.sza.fastmediasorter.util.image

import android.graphics.Bitmap
import com.sza.fastmediasorter.util.InPlaceFileReplacer
import java.io.File
import java.io.IOException

/**
 * The one way an image edit reaches a file: upright pixels in, the source's metadata out, and a staged
 * swap in between.
 */
object ImageFileEditor {

    /**
     * Writes [transform] of [source] to [output], which is [source] itself for an in-place edit.
     * @param tag distinguishes concurrent editors in the temporary file name.
     * @throws IOException when the source cannot be decoded, replaced or written; it keeps its bytes.
     */
    fun edit(source: File, output: File, tag: String, transform: (Bitmap) -> Bitmap) {
        if (output == source) {
            ImageSavePlan.blockFor(source.path)?.let { throw IOException("Cannot overwrite ${source.path}: $it") }
        }
        // Read before the replace: afterwards the path holds the re-encoded image without the tags.
        val metadata = ImageMetadataReader.read(source)
        val upright = UprightOrientation.decode(source)
        var edited: Bitmap? = null
        try {
            val result = transform(upright)
            edited = result
            // Two full-size bitmaps are the peak; drop the source before the encode allocates its buffers.
            if (result !== upright) upright.recycle()
            InPlaceFileReplacer.replaceWithBitmap(output, result, tag, metadata)
        } finally {
            if (!upright.isRecycled) upright.recycle()
            edited?.takeUnless { it.isRecycled }?.recycle()
        }
    }
}
