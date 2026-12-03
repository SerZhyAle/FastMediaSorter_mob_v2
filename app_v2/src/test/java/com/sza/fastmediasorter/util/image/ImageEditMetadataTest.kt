package com.sza.fastmediasorter.util.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import androidx.exifinterface.media.ExifInterface
import com.sza.fastmediasorter.domain.usecase.AdjustImageUseCase
import com.sza.fastmediasorter.domain.usecase.RotateImageUseCase
import com.sza.fastmediasorter.testing.ShadowBitmapRegionDecoderHost
import com.sza.fastmediasorter.ui.cameracapture.helpers.CapturedPhotoAspectCropper
import com.sza.fastmediasorter.util.ExifTimeWriter
import com.sza.fastmediasorter.util.PngTimeChunk
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** S5125: an edited photo keeps its metadata and stands the way the user saw it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34]) // Robolectric maxSdkVersion=34; targetSdkVersion=36 needs an explicit pin.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageEditMetadataTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context = RuntimeEnvironment.getApplication()
    private val rotate = RotateImageUseCase(context, mockk(relaxed = true))
    private val adjust = AdjustImageUseCase(context, mockk(relaxed = true), Dispatchers.Unconfined)

    @Test
    fun `an adjusted jpeg keeps its tags and is saved upright`() = runTest {
        val photo = photo("photo.jpg", Bitmap.CompressFormat.JPEG, ExifInterface.ORIENTATION_ROTATE_90)

        val result = adjust.execute(photo.path, AdjustImageUseCase.Adjustments(), recordStats = false)

        assertTrue(result.exceptionOrNull().toString(), result.isSuccess)
        assertSavedUpright(photo, width = SHORT_SIDE, height = LONG_SIDE)
    }

    @Test
    fun `png and webp carry the tags too`() = runTest {
        val photos = listOf(
            photo("photo.png", Bitmap.CompressFormat.PNG, ExifInterface.ORIENTATION_NORMAL),
            photo("photo.webp", Bitmap.CompressFormat.WEBP, ExifInterface.ORIENTATION_NORMAL),
        )

        photos.forEach { photo ->
            val result = adjust.execute(photo.path, AdjustImageUseCase.Adjustments(), recordStats = false)
            assertTrue(result.exceptionOrNull().toString(), result.isSuccess)
            assertSavedUpright(photo, width = LONG_SIDE, height = SHORT_SIDE)
        }
    }

    @Test
    fun `rotating a photo turns what the viewer shows`() = runTest {
        val photo = photo("photo.jpg", Bitmap.CompressFormat.JPEG, ExifInterface.ORIENTATION_ROTATE_90)

        rotate.execute(photo.path, QUARTER_TURN, recordStats = false).getOrThrow()

        assertSavedUpright(photo, width = LONG_SIDE, height = SHORT_SIDE)
        // Two clockwise quarter turns put the stored left half on the right.
        val saved = BitmapFactory.decodeFile(photo.path)
        assertTrue(Color.red(saved.getPixel(LONG_SIDE - 2, 2)) > Color.blue(saved.getPixel(LONG_SIDE - 2, 2)))
    }

    @Test
    fun `a format without an encoder is refused and can be edited into a copy`() = runTest {
        val source = photo("photo.heic", Bitmap.CompressFormat.PNG, orientation = null)
        val original = source.readBytes()
        val copy = File(source.parentFile, "copy.png")

        assertEquals(ImageSaveBlock.FORMAT_NOT_WRITABLE, ImageSavePlan.blockFor(source.path))
        assertTrue(rotate.execute(source.path, QUARTER_TURN, recordStats = false).isFailure)
        assertTrue(rotate.execute(source.path, QUARTER_TURN, recordStats = false, outputPath = copy.path).isSuccess)

        assertArrayEquals(original, source.readBytes())
        assertEquals(SHORT_SIDE, BitmapFactory.decodeFile(copy.path).width)
    }

    @Test
    fun `a copy takes an extension the app can write`() {
        assertEquals("a.jpg", ImageSavePlan.writableName("a.heic"))
        assertEquals("a.png", ImageSavePlan.writableName("a.bmp"))
        assertEquals("a.webp", ImageSavePlan.writableName("a.webp"))
    }

    @Test
    fun `a selection on a turned photo maps to the stored pixels under it`() {
        val quarterTurn = Matrix().apply { postRotate(QUARTER_TURN) }

        val stored = UprightOrientation.toStored(RectF(0f, 0f, 1f, HALF), quarterTurn)

        // The top half of the picture turned clockwise is the left half of the stored one.
        assertEquals(0f, stored.left, TOLERANCE)
        assertEquals(HALF, stored.right, TOLERANCE)
        assertEquals(0f, stored.top, TOLERANCE)
        assertEquals(1f, stored.bottom, TOLERANCE)
    }

    @Test
    fun `an xmp packet keeps its text, loses the turn and is dropped when it describes lost data`() {
        val packet = """<x tiff:Orientation="6" dc:title="Море"/>""".toByteArray()

        val kept = XmpPacketEditor.forUprightPixels(packet, LONG_SIDE)

        assertEquals("""<x tiff:Orientation="1" dc:title="Море"/>""", kept?.toString(Charsets.UTF_8))
        assertNull(XmpPacketEditor.forUprightPixels("""<x hdrgm:Version="1.0"/>""".toByteArray(), LONG_SIDE))
    }

    @Test
    fun `a broken exif block is dropped`() {
        assertNull(ExifBlockEditor.forUprightPixels(byteArrayOf(1, 2, 3), LONG_SIDE, SHORT_SIDE))
        assertNull(ExifBlockEditor.dateTimeOriginal(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `an edited png capture keeps its tIME chunk right after IHDR`() = runTest {
        val capture = photo("capture.png", Bitmap.CompressFormat.PNG, orientation = null)
        capture.writeBytes(PngTimeChunk.insertAfterIhdr(capture.readBytes(), CAPTURE_MILLIS))
        val before = capture.readBytes().copyOfRange(TIME_CHUNK_START, TIME_CHUNK_END)

        adjust.execute(capture.path, AdjustImageUseCase.Adjustments(), recordStats = false).getOrThrow()

        assertArrayEquals(before, capture.readBytes().copyOfRange(TIME_CHUNK_START, TIME_CHUNK_END))
    }

    @Test
    fun `a new jpeg drawing saved as png carries its capture second in tIME`() {
        val drawing = photo("drawing.jpg", Bitmap.CompressFormat.JPEG, orientation = null)
        assertTrue(ExifTimeWriter.writeCaptureTime(drawing, CAPTURE_MILLIS))
        val png = photo("blank.png", Bitmap.CompressFormat.PNG, orientation = null).readBytes()
        val donor = ImageMetadataReader.read(drawing)

        val saved = ImageMetadataWriter.embed(png, donor.withPngTimeFromExif(), LONG_SIDE, SHORT_SIDE)

        val expected = PngTimeChunk.insertAfterIhdr(png, CAPTURE_MILLIS)
        assertArrayEquals(
            expected.copyOfRange(TIME_CHUNK_START, TIME_CHUNK_END),
            saved.copyOfRange(TIME_CHUNK_START, TIME_CHUNK_END),
        )
        // An edit that is not a new drawing invents no capture time.
        assertNull(donor.pngTime)
    }

    @Test
    fun `a capture time alone leaves a webp copy as encoded`() {
        val webp = photo("copy.webp", Bitmap.CompressFormat.WEBP, orientation = null).readBytes()
        val metadata = ImageMetadata(pngTime = ByteArray(PngTimeChunk.DATA_SIZE))

        assertArrayEquals(webp, ImageMetadataWriter.embed(webp, metadata, LONG_SIDE, SHORT_SIDE))
    }

    private fun assertSavedUpright(photo: File, width: Int, height: Int) {
        val saved = BitmapFactory.decodeFile(photo.path)
        assertEquals(width, saved.width)
        assertEquals(height, saved.height)
        val exif = ExifInterface(photo.path)
        assertEquals(CAMERA, exif.getAttribute(ExifInterface.TAG_MODEL))
        assertEquals(0, exif.rotationDegrees)
        assertFalse(exif.hasThumbnail())
        assertEquals(width, exif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0))
        assertEquals(height, exif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0))
        assertEquals(listOf(photo.name), photo.parentFile!!.list()!!.toList())
    }

    /** A wide picture, red on its stored left half and blue on the right. */
    private fun photo(name: String, format: Bitmap.CompressFormat, orientation: Int?): File {
        val file = File(tempFolder.newFolder(), name)
        val bitmap = Bitmap.createBitmap(LONG_SIDE, SHORT_SIDE, Bitmap.Config.ARGB_8888)
        for (x in 0 until LONG_SIDE) {
            for (y in 0 until SHORT_SIDE) {
                bitmap.setPixel(x, y, if (x < LONG_SIDE / 2) Color.RED else Color.BLUE)
            }
        }
        file.outputStream().use { bitmap.compress(format, QUALITY, it) }
        bitmap.recycle()
        if (orientation != null) {
            ExifInterface(file.path).apply {
                setAttribute(ExifInterface.TAG_MODEL, CAMERA)
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, LONG_SIDE.toString())
                setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, SHORT_SIDE.toString())
                saveAttributes()
            }
        }
        return file
    }

    @Test
    @Config(shadows = [ShadowBitmapRegionDecoderHost::class])
    fun `both camera crops keep the GPS position of a geotagged shot`() {
        val narrowed = geotaggedShot("narrow.jpg")
        val zoomed = geotaggedShot("zoom.jpg")
        val beforeZoom = zoomed.readBytes()

        CapturedPhotoAspectCropper.cropToRatio(narrowed, NARROW_RATIO)
        CapturedPhotoAspectCropper.cropCenter(zoomed, ZOOM_FACTOR)

        // Both crops swallow their failures, so first prove that each one really rewrote the file.
        assertEquals((LONG_SIDE / NARROW_RATIO).toInt(), BitmapFactory.decodeFile(narrowed.path).height)
        assertFalse(beforeZoom.contentEquals(zoomed.readBytes()))
        listOf(narrowed, zoomed).forEach { shot ->
            val position = ExifInterface(shot.path).latLong
            assertNotNull(position)
            assertEquals(LATITUDE, position!![0], COORDINATE_DELTA)
            assertEquals(LONGITUDE, position[1], COORDINATE_DELTA)
        }
    }

    private fun geotaggedShot(name: String): File {
        val shot = photo(name, Bitmap.CompressFormat.JPEG, ExifInterface.ORIENTATION_NORMAL)
        ExifInterface(shot.path).apply {
            setLatLong(LATITUDE, LONGITUDE)
            saveAttributes()
        }
        return shot
    }

    private companion object {
        const val LONG_SIDE = 32
        const val SHORT_SIDE = 16
        const val QUALITY = 100
        const val QUARTER_TURN = 90f
        const val HALF = 0.5f
        const val TOLERANCE = 0.001f
        const val CAMERA = "TestCam"
        const val NARROW_RATIO = 4f
        const val ZOOM_FACTOR = 2f
        const val LATITUDE = 50.5
        const val LONGITUDE = 30.25
        const val COORDINATE_DELTA = 0.000001
        const val CAPTURE_MILLIS = 1_791_400_000_000L

        // Signature and IHDR take 33 bytes; a tIME chunk is 19.
        const val TIME_CHUNK_START = 33
        const val TIME_CHUNK_END = 52
    }
}
