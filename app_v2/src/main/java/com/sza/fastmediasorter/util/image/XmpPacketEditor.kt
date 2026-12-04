package com.sza.fastmediasorter.util.image

/** Corrects an XMP packet for re-encoded, upright pixels. */
internal object XmpPacketEditor {

    // These describe data appended after the old image (gain map, motion video), which a re-encode drops.
    private val APPENDED_DATA_MARKERS = listOf("hdrgm:", "Container:Directory", "MotionPhoto", "MicroVideo")
    private val ORIENTATION = Regex("""(tiff:Orientation\s*(?:=\s*["']|>\s*))[2-8]""")
    private val THUMBNAILS = Regex("""<xmp:Thumbnails>.*?</xmp:Thumbnails>""", RegexOption.DOT_MATCHES_ALL)
    private val PANORAMA_WIDTH = Regex("""GPano:CroppedAreaImageWidthPixels\s*(?:=\s*["']|>\s*)(\d+)""")

    /** @return the corrected packet, or null when it describes an image the edit no longer is. */
    fun forUprightPixels(packet: ByteArray, width: Int): ByteArray? {
        // Latin-1 maps every byte to one char and back, so UTF-8 text passes through untouched.
        val text = String(packet, Charsets.ISO_8859_1)
        val staleAppendix = APPENDED_DATA_MARKERS.any { it in text }
        val stalePanorama = "GPano:" in text &&
            PANORAMA_WIDTH.find(text)?.groupValues?.get(1)?.toIntOrNull() != width
        if (staleAppendix || stalePanorama) return null
        return text.replace(THUMBNAILS, "")
            .replace(ORIENTATION) { "${it.groupValues[1]}1" }
            .toByteArray(Charsets.ISO_8859_1)
    }
}
