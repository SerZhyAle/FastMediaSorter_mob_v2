package com.sza.fastmediasorter.util.image

import androidx.exifinterface.media.ExifInterface
import com.sza.fastmediasorter.domain.model.PhotoMetadataEditSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32

// ExifInterface.setAttribute reads android.util.Pair, which the plain JVM stub answers with nulls.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhotoMetadataEditorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `apply clean share strips GPS camera software XMP and IPTC while keeping original untouched`() {
        val source = File(tempFolder.root, "sample.jpg")
        source.writeBytes(buildMinimalJpegWithXmpAndIptc())
        val exif = ExifInterface(source.absolutePath)
        exif.setAttribute(ExifInterface.TAG_MAKE, "PixelMaker")
        exif.setAttribute(ExifInterface.TAG_MODEL, "Pixel 9")
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "CameraApp 1.0")
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "46/1,29/1,0/1")
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "30/1,44/1,0/1")
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
        exif.saveAttributes()

        val originalBytes = source.readBytes()
        val cleaned = File(tempFolder.root, "cleaned.jpg")
        val stageDir = File(tempFolder.root, "stage")

        val result = PhotoMetadataEditor.apply(source, cleaned, PhotoMetadataEditSpec.CLEAN_SHARE, stageDir)

        assertTrue(result.isSuccess)
        assertArrayEquals(originalBytes, source.readBytes())

        val cleanedExif = ExifInterface(cleaned.absolutePath)
        assertNull(cleanedExif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        assertNull(cleanedExif.getAttribute(ExifInterface.TAG_MAKE))
        assertNull(cleanedExif.getAttribute(ExifInterface.TAG_MODEL))
        assertNull(cleanedExif.getAttribute(ExifInterface.TAG_SOFTWARE))
        assertEquals(
            ExifInterface.ORIENTATION_ROTATE_90,
            cleanedExif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED),
        )
        val cleanedAux = ImageMetadataReader.read(cleaned)
        assertNull(cleanedAux.xmp)
        assertNull(cleanedAux.iptc)
    }

    @Test
    fun `apply shifts capture time by plus 2 hours and updates description`() {
        val source = File(tempFolder.root, "trip.jpg")
        source.writeBytes(buildMinimalJpegWithXmpAndIptc())
        val exif = ExifInterface(source.absolutePath)
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:05:10 12:00:00")
        exif.setAttribute(ExifInterface.TAG_DATETIME, "2026:05:10 12:00:00")
        exif.saveAttributes()

        val summaryBefore = PhotoMetadataEditor.inspect(source)
        assertTrue(summaryBefore.hasDateTime)
        val beforeMillis = summaryBefore.dateTimeOriginalMillis!!

        val stageDir = File(tempFolder.root, "stage")
        val twoHoursMs = 2L * 60L * 60L * 1000L
        val result = PhotoMetadataEditor.apply(
            sourceFile = source,
            targetFile = source,
            spec = PhotoMetadataEditSpec(shiftDateTimeMillis = twoHoursMs, setDescription = "Odesa coast"),
            stageDir = stageDir,
        )

        assertTrue(result.isSuccess)
        val summaryAfter = PhotoMetadataEditor.inspect(source)
        assertEquals(beforeMillis + twoHoursMs, summaryAfter.dateTimeOriginalMillis)
        assertEquals("Odesa coast", summaryAfter.description)
    }

    @Test
    fun `apply strips PNG text chunks while keeping IHDR and IDAT`() {
        val source = File(tempFolder.root, "shot.png")
        source.writeBytes(buildMinimalPngWithText())
        val stageDir = File(tempFolder.root, "stage")

        val result = PhotoMetadataEditor.apply(
            sourceFile = source,
            targetFile = source,
            spec = PhotoMetadataEditSpec(stripAllRemovable = true),
            stageDir = stageDir,
        )

        assertTrue(result.isSuccess)
        val aux = ImageMetadataReader.read(source)
        assertNull(aux.xmp)
        assertFalse(String(source.readBytes(), Charsets.ISO_8859_1).contains("SecretAuthor"))
    }

    @Test
    fun `apply rejects unsupported gif format and leaves file untouched`() {
        val gif = File(tempFolder.root, "anim.gif")
        val original = "GIF89a\u0001\u0000\u0001\u0000\u0000\u0000\u0000;".toByteArray(Charsets.ISO_8859_1)
        gif.writeBytes(original)

        val result = PhotoMetadataEditor.apply(
            sourceFile = gif,
            targetFile = gif,
            spec = PhotoMetadataEditSpec.CLEAN_SHARE,
            stageDir = File(tempFolder.root, "stage"),
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is UnsupportedPhotoMetadataFormatException)
        assertArrayEquals(original, gif.readBytes())
    }

    private fun buildMinimalJpegWithXmpAndIptc(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        val xmpPayload = ("http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta/>").toByteArray(Charsets.ISO_8859_1)
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte()))
        out.write(ByteBuffer.allocate(2).putShort((xmpPayload.size + 2).toShort()).array())
        out.write(xmpPayload)
        val iptcPayload = PhotoshopResources.writeIptc("iptc-test".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(0xFF.toByte(), 0xED.toByte()))
        out.write(ByteBuffer.allocate(2).putShort((iptcPayload.size + 2).toShort()).array())
        out.write(iptcPayload)
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun buildMinimalPngWithText(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(pngChunk("IHDR", ByteArray(13)))
        out.write(pngChunk("tEXt", "Author\u0000SecretAuthor".toByteArray(Charsets.ISO_8859_1)))
        out.write(pngChunk("IDAT", byteArrayOf(0x78, 0x9C.toByte(), 0x03, 0x00, 0x00, 0x00, 0x00, 0x01)))
        out.write(pngChunk("IEND", ByteArray(0)))
        return out.toByteArray()
    }

    private fun pngChunk(type: String, data: ByteArray): ByteArray {
        val typed = type.toByteArray(Charsets.ISO_8859_1) + data
        val crc = CRC32().apply { update(typed) }.value.toInt()
        return ByteBuffer.allocate(8 + typed.size)
            .putInt(data.size)
            .put(typed)
            .putInt(crc)
            .array()
    }
}
