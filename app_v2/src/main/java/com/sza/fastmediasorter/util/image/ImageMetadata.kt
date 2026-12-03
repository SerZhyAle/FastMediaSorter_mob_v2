package com.sza.fastmediasorter.util.image

import com.sza.fastmediasorter.util.PngTimeChunk

/**
 * Metadata of a photo in container-neutral form, so an edit can carry it from a JPEG, PNG, WebP or
 * HEIF donor into whatever the edited copy is encoded as.
 *
 * @property exif the TIFF block of the donor's EXIF, without the `Exif\0\0` prefix.
 * @property xmp the XMP packet.
 * @property iptc the IPTC-NAA record.
 * @property pngTime the data of the donor's PNG `tIME` chunk, where CAPTURE-OUTPUT rule 16 keeps the
 *   capture second of a PNG. Only a PNG output has a carrier for it.
 */
class ImageMetadata(
    val exif: ByteArray? = null,
    val xmp: ByteArray? = null,
    val iptc: ByteArray? = null,
    val pngTime: ByteArray? = null,
) {

    val isEmpty: Boolean get() = exif == null && xmp == null && iptc == null && pngTime == null

    /** The same metadata corrected for a saved bitmap of [width] x [height] whose pixels stand upright. */
    fun forUprightPixels(width: Int, height: Int): ImageMetadata = ImageMetadata(
        exif = exif?.let { ExifBlockEditor.forUprightPixels(it, width, height) },
        xmp = xmp?.let { XmpPacketEditor.forUprightPixels(it, width) },
        iptc = iptc,
        pngTime = pngTime,
    )

    /**
     * For a new drawing, which is born a JPEG dated in EXIF and may first be saved as a PNG: `tIME` then
     * takes the second of `DateTimeOriginal`. An edit of an existing picture must not call this - it
     * carries what the donor had and adds no capture time of its own.
     */
    fun withPngTimeFromExif(): ImageMetadata {
        if (pngTime != null) return this
        val captured = exif?.let(ExifBlockEditor::dateTimeOriginal)?.let(PngTimeChunk::timeDataOfExif)
        return ImageMetadata(exif, xmp, iptc, captured)
    }

    companion object {
        val EMPTY = ImageMetadata()
        internal const val EXIF_PREFIX = "Exif\u0000\u0000"
    }
}

internal fun ByteArray.startsWithAscii(text: String, offset: Int = 0): Boolean =
    size >= offset + text.length && text.indices.all { this[offset + it] == text[it].code.toByte() }

internal fun ByteArray.withoutExifPrefix(): ByteArray =
    if (startsWithAscii(ImageMetadata.EXIF_PREFIX)) copyOfRange(ImageMetadata.EXIF_PREFIX.length, size) else this
