package com.sza.fastmediasorter.ui.tourist.helpers

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.panel.AppLaunchPanelRouteIntents
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import com.sza.fastmediasorter.ui.tourist.counter.TouristCounterActivity
import com.sza.fastmediasorter.ui.tourist.customization.TouristTileCustomizationActivity
import com.sza.fastmediasorter.ui.tourist.hikes.TouristHikeLogActivity
import java.util.Locale

/**
 * S2922: manages map, sharing, and clipboard actions for the Tourist dashboard.
 */
class TouristActionsManager(
    private val context: Context,
) {

    fun openMap(
        latitude: Double?,
        longitude: Double?,
        @StringRes missingLocationMessageRes: Int = R.string.tourist_status_no_fix,
    ) {
        if (latitude != null && longitude != null) {
            val uriStr = String.format(Locale.US, "geo:%f,%f?q=%f,%f", latitude, longitude, latitude, longitude)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr))
            tryStartActivity(intent) {
                // Fallback to web maps URL if no dedicated maps app is installed
                val webUri = String.format(Locale.US, "https://www.google.com/maps?q=%f,%f", latitude, longitude)
                tryStartActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUri)))
            }
        } else {
            val genericGeo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
            tryStartActivity(genericGeo) {
                Toast.makeText(context, missingLocationMessageRes, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun shareLocation(
        latitude: Double?,
        longitude: Double?,
        @StringRes missingLocationMessageRes: Int = R.string.tourist_status_no_fix,
    ) {
        if (latitude != null && longitude != null) {
            val mapUrl = String.format(Locale.US, "https://maps.google.com/?q=%f,%f", latitude, longitude)
            val latStr = String.format(Locale.US, "%.5f", latitude)
            val lonStr = String.format(Locale.US, "%.5f", longitude)
            val shareBody = context.getString(R.string.tourist_share_template, latStr, lonStr) + "\n" + mapUrl

            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.tourist_share_subject))
                putExtra(Intent.EXTRA_TEXT, shareBody)
            }
            val chooser = Intent.createChooser(sendIntent, context.getString(R.string.tourist_action_share_location))
            tryStartActivity(chooser)
        } else {
            Toast.makeText(context, missingLocationMessageRes, Toast.LENGTH_SHORT).show()
        }
    }

    fun copyCoordinates(latitude: Double?, longitude: Double?) {
        if (latitude != null && longitude != null) {
            val text = String.format(Locale.US, "%.5f, %.5f", latitude, longitude)
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = ClipData.newPlainText("Coordinates", text)
            clipboard?.setPrimaryClip(clip)
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * FMSAND-5773: copies any displayed Tourist tile value, preserving [copyCoordinates] for GPS
     * coordinates and guarding missing ("--") readings with a brief explanation.
     */
    fun copyTileValue(
        tile: TouristTileType,
        content: TouristTileContent,
        state: TouristDashboardState,
    ): Boolean = if (tile == TouristTileType.COORDINATES) {
        copyCoordinatesOrExplain(state.latitude, state.longitude)
    } else {
        copyFormattedTile(content)
    }

    private fun copyCoordinatesOrExplain(latitude: Double?, longitude: Double?): Boolean =
        if (latitude != null && longitude != null) {
            copyCoordinates(latitude, longitude)
            true
        } else {
            Toast.makeText(context, R.string.tourist_copy_no_value, Toast.LENGTH_SHORT).show()
            false
        }

    private fun copyFormattedTile(content: TouristTileContent): Boolean {
        val text = content.formatCopyText(context)
        return if (text == null) {
            Toast.makeText(context, R.string.tourist_copy_no_value, Toast.LENGTH_SHORT).show()
            false
        } else {
            val label = context.getString(content.labelRes)
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(context, context.getString(R.string.tourist_copied_value, text), Toast.LENGTH_SHORT).show()
            true
        }
    }

    /**
     * S3216: opens the distress signal from the Tourist dashboard.
     *
     * The route's own intent builder rather than a hand-built one, so the dashboard button, the programs
     * menu and a launcher cell all land on the same window with the same flags.
     */
    fun launchSos() {
        tryStartActivity(AppLaunchPanelRouteIntents.sos(context))
    }

    /**
     * S4182: opens the stopwatch from the Tourist dashboard tile.
     */
    fun launchStopwatch() {
        tryStartActivity(AppLaunchPanelRouteIntents.stopwatch(context))
    }

    /** S4184: opens the tally counter from its hero card. */
    fun launchCounter() {
        tryStartActivity(TouristCounterActivity.createIntent(context))
    }

    /** FMSAND-5666: opens the Hike Log from its button or the Trip Distance hero card. */
    fun launchHikeLog() {
        tryStartActivity(TouristHikeLogActivity.createIntent(context))
    }

    /** FMSAND-5668: opens the Tourist dashboard tile customization screen. */
    fun launchTileCustomization() {
        tryStartActivity(TouristTileCustomizationActivity.createIntent(context))
    }

    /**
     * FMSAND-5667: opens the camera torch toggle when hardware flash is present, or falls back to
     * the full-screen front flashlight lamp on flashless devices.
     */
    fun launchLights() {
        val intent = if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) {
            AppLaunchPanelRouteIntents.physicalFlashlight(context)
        } else {
            AppLaunchPanelRouteIntents.frontFlashlight(context)
        }
        tryStartActivity(intent)
    }

    private fun tryStartActivity(intent: Intent, onFallback: (() -> Unit)? = null) {
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure {
            onFallback?.invoke()
        }
    }
}
