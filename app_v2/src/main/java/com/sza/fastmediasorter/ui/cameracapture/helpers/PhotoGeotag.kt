package com.sza.fastmediasorter.ui.cameracapture.helpers

import android.content.Context
import android.location.Location
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.exifinterface.media.ExifInterface
import com.sza.fastmediasorter.R
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** S5107: why a photo taken with the geotag switched on carries no location. */
enum class PhotoGeotagMiss(@StringRes val messageRes: Int) {
    NO_PERMISSION(R.string.camera_geotag_missed_no_permission),
    NO_FIX(R.string.camera_geotag_missed_no_fix),
    WRITE_FAILED(R.string.camera_geotag_missed_write_failed),
}

/** S5107: what the geotag setting asks of one shot, settled at the shutter. */
sealed interface PhotoGeotag {

    /** The setting is off: the photo gets no location and nothing is said about it. */
    data object Off : PhotoGeotag

    class Fix(val location: Location) : PhotoGeotag

    class Missed(val reason: PhotoGeotagMiss) : PhotoGeotag
}

/** A toast on the application context, so the notice outlives a screen that closes with its shot. */
fun PhotoGeotagMiss.showToast(context: Context) {
    Toast.makeText(context.applicationContext, messageRes, Toast.LENGTH_LONG).show()
}

/**
 * CAPTURE-OUTPUT rule 16 and 0.11 Part B. The app writes the location itself, after every re-encode,
 * instead of handing it to CameraX: that writer stamps altitude and speed even when the fix carries
 * neither, which the contract forbids, and it cannot tell the user the position is missing.
 *
 * Freshness policy: no maximum age and no accuracy threshold. The newest fix the device holds is
 * used, and the setting's description tells the user so.
 */
object PhotoGeotagWriter {

    private const val GPS_DATE_PATTERN = "yyyy:MM:dd"
    private const val GPS_TIME_PATTERN = "HH:mm:ss"
    private const val MAX_LATITUDE = 90.0
    private const val MAX_LONGITUDE = 180.0

    /** The OS grant alone never yields a location: without [optedIn] the answer is always Off. */
    fun resolve(optedIn: Boolean, permissionHeld: Boolean, fix: Location?): PhotoGeotag = when {
        !optedIn -> PhotoGeotag.Off
        !permissionHeld -> PhotoGeotag.Missed(PhotoGeotagMiss.NO_PERMISSION)
        fix == null || !fix.hasUsableCoordinates() -> PhotoGeotag.Missed(PhotoGeotagMiss.NO_FIX)
        else -> PhotoGeotag.Fix(fix)
    }

    /**
     * Blocking file IO for a [PhotoGeotag.Fix], nothing for the other two.
     * @return why a wanted location is absent from [file], or null when nothing is missing.
     */
    fun apply(file: File, geotag: PhotoGeotag): PhotoGeotagMiss? = when (geotag) {
        PhotoGeotag.Off -> null
        is PhotoGeotag.Missed -> geotag.reason
        is PhotoGeotag.Fix -> if (write(file, geotag.location)) null else PhotoGeotagMiss.WRITE_FAILED
    }

    // A failed save leaves the photo as it was: ExifInterface restores the original bytes itself.
    private fun write(file: File, location: Location): Boolean = runCatching {
        val exif = ExifInterface(file.absolutePath)
        exif.setLatLong(location.latitude, location.longitude)
        if (location.hasAltitude()) exif.setAltitude(location.altitude)
        if (location.time > 0L) exif.setGpsTime(location.time)
        exif.saveAttributes()
        ExifInterface(file.absolutePath).latLong != null
    }.getOrElse { error ->
        Timber.w(error, "PhotoGeotagWriter: location not written")
        false
    }

    private fun ExifInterface.setGpsTime(utcMillis: Long) {
        setAttribute(ExifInterface.TAG_GPS_DATESTAMP, formatUtc(GPS_DATE_PATTERN, utcMillis))
        setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, formatUtc(GPS_TIME_PATTERN, utcMillis))
    }

    private fun formatUtc(pattern: String, millis: Long): String =
        SimpleDateFormat(pattern, Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))

    // NaN fails both range checks, so it needs no test of its own.
    private fun Location.hasUsableCoordinates(): Boolean =
        latitude in -MAX_LATITUDE..MAX_LATITUDE && longitude in -MAX_LONGITUDE..MAX_LONGITUDE
}
