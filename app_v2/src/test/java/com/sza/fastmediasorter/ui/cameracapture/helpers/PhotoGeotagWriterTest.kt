package com.sza.fastmediasorter.ui.cameracapture.helpers

import android.graphics.Bitmap
import android.location.Location
import android.location.LocationManager
import androidx.exifinterface.media.ExifInterface
import com.sza.fastmediasorter.domain.model.AppSettings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

/** CAPTURE-OUTPUT rule 16 and 0.11 Part B item 4: the opt-in camera photo geotag (S5107). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhotoGeotagWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `geotag is off by default`() {
        assertFalse(AppSettings().cameraGeotagEnabled)
    }

    @Test
    fun `location grant alone writes no GPS`() {
        val photo = photo()
        val before = photo.readBytes()

        val geotag = PhotoGeotagWriter.resolve(optedIn = false, permissionHeld = true, fix = fix(50.45, 30.52))

        assertSame(PhotoGeotag.Off, geotag)
        assertNull(PhotoGeotagWriter.apply(photo, geotag))
        assertArrayEquals(before, photo.readBytes())
        assertNull(ExifInterface(photo.absolutePath).latLong)
    }

    @Test
    fun `northern and eastern fix is written as rational DMS`() {
        val exif = tagged(fix(50.5, 30.25))

        assertEquals("N", exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF))
        assertEquals("E", exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF))
        assertEquals("50/1,30/1,0/10000000", exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        assertEquals("30/1,15/1,0/10000000", exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE))
    }

    @Test
    fun `southern and western fix takes the opposite hemisphere refs`() {
        val exif = tagged(fix(-33.5, -70.75))

        assertEquals("S", exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF))
        assertEquals("W", exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF))
        val position = exif.latLong
        assertNotNull(position)
        assertEquals(-33.5, position!![0], COORDINATE_DELTA)
        assertEquals(-70.75, position[1], COORDINATE_DELTA)
    }

    @Test
    fun `zero coordinates are a valid position`() {
        val exif = tagged(fix(0.0, 0.0))

        assertEquals("N", exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF))
        assertEquals("E", exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF))
        assertNotNull(exif.latLong)
    }

    @Test
    fun `altitude and GPS time are not fabricated`() {
        val exif = tagged(fix(50.5, 30.25))

        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_ALTITUDE))
        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF))
        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_TIMESTAMP))
        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_DATESTAMP))
    }

    @Test
    fun `supplied altitude and GPS time are written`() {
        val location = fix(50.5, 30.25).apply {
            altitude = -12.0
            time = FIX_TIME_UTC_MILLIS
        }

        val exif = tagged(location)

        assertEquals(-12.0, exif.getAltitude(Double.NaN), COORDINATE_DELTA)
        assertEquals("2026:01:01", exif.getAttribute(ExifInterface.TAG_GPS_DATESTAMP))
        assertNotNull(exif.getAttribute(ExifInterface.TAG_GPS_TIMESTAMP))
    }

    @Test
    fun `re-encode tag copy preserves the GPS position`() {
        val source = photo("source.jpg")
        PhotoGeotagWriter.apply(source, PhotoGeotag.Fix(fix(50.5, 30.25)))
        val target = photo("target.jpg")

        restoreExif(ExifInterface(source.absolutePath), target)

        val position = ExifInterface(target.absolutePath).latLong
        assertNotNull(position)
        assertEquals(50.5, position!![0], COORDINATE_DELTA)
        assertEquals(30.25, position[1], COORDINATE_DELTA)
    }

    @Test
    fun `missing permission keeps the photo and reports it`() {
        assertMissed(
            PhotoGeotagWriter.resolve(optedIn = true, permissionHeld = false, fix = fix(50.5, 30.25)),
            PhotoGeotagMiss.NO_PERMISSION,
        )
    }

    @Test
    fun `missing fix keeps the photo and reports it`() {
        assertMissed(
            PhotoGeotagWriter.resolve(optedIn = true, permissionHeld = true, fix = null),
            PhotoGeotagMiss.NO_FIX,
        )
    }

    @Test
    fun `unusable coordinates count as no fix`() {
        listOf(fix(Double.NaN, 30.0), fix(91.0, 30.0), fix(50.0, 181.0)).forEach { location ->
            assertMissed(
                PhotoGeotagWriter.resolve(optedIn = true, permissionHeld = true, fix = location),
                PhotoGeotagMiss.NO_FIX,
            )
        }
    }

    @Test
    fun `failed write keeps the file and reports it`() {
        val broken = tempFolder.newFile("broken.jpg").apply { writeText("not a photo") }
        val before = broken.readBytes()

        val miss = PhotoGeotagWriter.apply(broken, PhotoGeotag.Fix(fix(50.5, 30.25)))

        assertEquals(PhotoGeotagMiss.WRITE_FAILED, miss)
        assertArrayEquals(before, broken.readBytes())
    }

    private fun assertMissed(geotag: PhotoGeotag, expected: PhotoGeotagMiss) {
        val photo = photo("missed_${tempFolder.root.list()?.size}.jpg")
        val before = photo.readBytes()

        assertEquals(expected, PhotoGeotagWriter.apply(photo, geotag))
        assertArrayEquals(before, photo.readBytes())
    }

    private fun tagged(location: Location): ExifInterface {
        val photo = photo()
        assertNull(PhotoGeotagWriter.apply(photo, PhotoGeotagWriter.resolve(true, true, location)))
        return ExifInterface(photo.absolutePath)
    }

    private fun fix(latitude: Double, longitude: Double): Location =
        Location(LocationManager.NETWORK_PROVIDER).also {
            it.latitude = latitude
            it.longitude = longitude
        }

    private fun photo(name: String = "photo.jpg"): File {
        val file = tempFolder.newFile(name)
        val bitmap = Bitmap.createBitmap(PHOTO_EDGE, PHOTO_EDGE, Bitmap.Config.ARGB_8888)
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, PHOTO_QUALITY, it) }
        bitmap.recycle()
        return file
    }

    private companion object {
        const val COORDINATE_DELTA = 0.000001
        const val FIX_TIME_UTC_MILLIS = 1_767_225_600_000L
        const val PHOTO_EDGE = 10
        const val PHOTO_QUALITY = 90
    }
}
