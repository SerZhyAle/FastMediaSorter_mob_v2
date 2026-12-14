package com.sza.fastmediasorter.ui.settings.search

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.sza.fastmediasorter.core.util.DeviceCapabilities
import com.sza.fastmediasorter.core.util.GmsAvailabilityChecker
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-row device-feature filter for the settings-search index. Some rows live in an
 * always-available section (so [SettingsSearchAvailability] cannot drop them) and survive the
 * flavor/DI [SettingsSearchCapabilityGate], yet are hidden at runtime when the device lacks a
 * hardware/OS capability the owning fragment checks. Indexing them anyway yields dead search
 * results: search returns the row, tapping it lands on a screen where it is GONE.
 *
 * This is the device axis, complementary to [SettingsSearchCapabilityGate] (flavor/DI/compile
 * axis). Both are ANDed in [SettingsSearchRegistry], so a row gated on both axes (the camera-OCR
 * rows) must pass each. Each branch mirrors a runtime predicate so search visibility cannot drift
 * from UI visibility:
 *  - `rowEnablePip` / `rowStreamsEnablePip` (S2787) - `PlaybackSettingsFragment` and
 *    `StreamsSettingsFragment` show their PiP wrapper only on API 31+ (PiP support). Both copies
 *    write the same flag, so they must leave the index at the same threshold.
 *  - `rowFollowSystemRotation` / `rowFollowSystemRotationPlayer` - `OperationsSettingsFragment` /
 *    `PlaybackSettingsFragment` show the rotation rows only when an accelerometer is present.
 *  - `rowCameraOcrTranslationEnabled` / `rowCameraOcrOnly` - `OperationsSettingsFragment` shows the
 *    camera-OCR rows only when [DeviceCapabilities.isOcrSupported] (RAM + API floor for ML Kit).
 *    The font rows are not in this list: subtitles, EPUB books and lyrics read them without OCR.
 *
 * No `BuildConfig` is read (Rule 14): the signals are pure device/OS facts. Transient action
 * buttons whose absence is dominated by runtime permission state (the notification-permission
 * buttons) are de-indexed at the source (S0604) rather than gated here - their dead-ness is mutable
 * runtime state, not a device-feature axis.
 */
@Singleton
class SettingsSearchDeviceFeatureGate @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val supportsPictureInPicture: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private val hasAccelerometer: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER)
    }

    private val supportsOcr: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        DeviceCapabilities.isOcrSupported(context)
    }

    private val hasPlayServices: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        GmsAvailabilityChecker.isPlayServicesPresent(context)
    }

    fun isAvailable(key: String): Boolean =
        decide(key, supportsPictureInPicture, hasAccelerometer, supportsOcr, hasPlayServices)

    internal companion object {
        /** Pure decision table - extracted so the key->signal mapping is unit-testable without a Context. */
        @VisibleForTesting
        internal fun decide(
            key: String,
            supportsPictureInPicture: Boolean,
            hasAccelerometer: Boolean,
            supportsOcr: Boolean,
            hasPlayServices: Boolean = true
        ): Boolean = when (key) {
            "rowEnablePip", "rowStreamsEnablePip" -> supportsPictureInPicture
            "rowFollowSystemRotation", "rowFollowSystemRotationPlayer" -> hasAccelerometer
            // On a device that fails DeviceCapabilities.isOcrSupported these rows are GONE in the UI,
            // so indexing them would produce dead search results.
            "rowCameraOcrTranslationEnabled", "rowCameraOcrOnly" -> supportsOcr
            // Google Drive backup/restore requires Play Services (Credential Manager); hidden on Quest/AOSP.
            "btnBackup", "btnRestore" -> hasPlayServices
            else -> true
        }
    }
}
