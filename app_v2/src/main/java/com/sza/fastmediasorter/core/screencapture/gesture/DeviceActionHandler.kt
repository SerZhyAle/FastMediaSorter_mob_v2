package com.sza.fastmediasorter.core.screencapture.gesture

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.provider.Settings
import com.sza.fastmediasorter.domain.model.ScreenshotGestureAction
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S1038: runs the device-control edge-gesture actions (DEVICE picker group) that need no camera
 * preview - the flashlight toggle (via [CameraManager.setTorchMode]) and the system-brightness presets
 * (via [Settings.System], gated on `WRITE_SETTINGS`). Singleton so the best-effort torch state survives
 * across gestures. [handle] returns false for actions it does not own so the dispatcher can try the
 * next handler.
 * S2386: expands status bar panels (notification shade / quick settings) via StatusBarManager reflection.
 */
@Singleton
class DeviceActionHandler @Inject constructor() {

    // The camera framework has no torch-state getter, so this mirrors the state the camera reported:
    // setTorch writes it after a successful call, reportTorchState after a change made elsewhere. The
    // callback that feeds reportTorchState lives in FlashlightShortcutNotifier and is balanced to the
    // entry being shown - a process-lifetime listener here would outlive every subscriber.
    @Volatile
    private var torchEnabled = false

    // OFF must reach the unit ON used, and the camera list can come back empty while the camera
    // provider restarts.
    @Volatile
    private var litCameraId: String? = null

    /**
     * S2776: the shade shortcut renders "lit" or "dark" and this is the only place that knows which.
     * Read-only on purpose - the state is written by [setTorch] and [reportTorchState] only, and a
     * subscriber that needs it to be authoritative registers its own torch callback while it is showing.
     */
    val isTorchOn: Boolean get() = torchEnabled

    /** Returns true when [action] is a device-control action this handler owns (performed or degraded). */
    fun handle(context: Context, action: ScreenshotGestureAction): Boolean {
        return when (action) {
            // A device with no usable torch still owns the gesture: false here would make the dispatcher
            // read it as capture-backed and take a screenshot instead.
            ScreenshotGestureAction.TOGGLE_FLASHLIGHT -> {
                toggleFlashlight(context)
                true
            }
            ScreenshotGestureAction.BRIGHTNESS_MAX -> {
                setBrightness(context, BRIGHTNESS_MAX_VALUE)
                true
            }
            ScreenshotGestureAction.BRIGHTNESS_NORMAL -> {
                setBrightness(context, BRIGHTNESS_NORMAL_VALUE)
                true
            }
            ScreenshotGestureAction.OPEN_NOTIFICATION_SHADE -> expandNotificationShade(context)
            ScreenshotGestureAction.OPEN_QUICK_SETTINGS -> expandQuickSettings(context)
            else -> false
        }
    }

    /** Toggles the physical camera flash and reports whether this device could accept the operation. */
    fun toggleFlashlight(context: Context): Boolean = setTorch(context, !torchEnabled)

    /**
     * Drives the physical camera flash to [enabled] and reports whether the device accepted it.
     *
     * S2516: safe to call with the state the torch is already in. A screen that lights the torch on
     * entry must extinguish it on exit whoever lit it, and a toggle cannot promise that - it would
     * hand back a lit torch to a caller that found one already burning.
     */
    fun setTorch(context: Context, enabled: Boolean): Boolean {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        val flashCameraId = cameraManager?.let { manager ->
            litCameraId.takeUnless { enabled } ?: findFlashCameraId(manager)
        }
        return when {
            cameraManager == null -> {
                Timber.w("DeviceActionHandler: CameraManager unavailable, flashlight ignored")
                false
            }
            flashCameraId == null -> {
                Timber.w("DeviceActionHandler: no flash unit on this device, flashlight ignored")
                false
            }
            else -> runCatching {
                cameraManager.setTorchMode(flashCameraId, enabled)
                torchEnabled = enabled
                litCameraId = flashCameraId.takeIf { enabled }
                true
            }.onFailure { Timber.w(it, "DeviceActionHandler: setTorchMode failed") }.getOrDefault(false)
        }
    }

    /**
     * S5171: a torch change made outside this handler (quick settings, another app) must reach the state
     * the next toggle starts from, or the first tap re-requests the state the torch is already in.
     */
    fun reportTorchState(enabled: Boolean) {
        torchEnabled = enabled
    }

    /** S5141: whether a flash unit exists at all, readable before any torch call is made. */
    fun hasFlashUnit(context: Context): Boolean {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        return cameraManager?.let(::findFlashCameraId) != null
    }

    /** The first camera carrying a flash unit, or null when this device has none. */
    private fun findFlashCameraId(manager: CameraManager): String? = runCatching {
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    }.getOrNull()

    private fun setBrightness(context: Context, value: Int) {
        if (!Settings.System.canWrite(context)) {
            // The WRITE_SETTINGS grant flow lives in the settings UI (S1038 phase 06); without the grant
            // the action stays inactive rather than failing silently into a system exception.
            Timber.w("DeviceActionHandler: WRITE_SETTINGS not granted, brightness action skipped")
            return
        }
        runCatching {
            // A written value only takes effect in manual mode; auto-brightness would override it at once.
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
            )
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
        }.onFailure { Timber.w(it, "DeviceActionHandler: failed to set brightness") }
    }

    private fun expandNotificationShade(context: Context): Boolean {
        return expandStatusBarPanel(context, "expandNotificationsPanel")
    }

    private fun expandQuickSettings(context: Context): Boolean {
        return expandStatusBarPanel(context, "expandSettingsPanel")
    }

    @SuppressLint("WrongConstant")
    private fun expandStatusBarPanel(context: Context, methodName: String): Boolean {
        return runCatching {
            val statusBarService = context.getSystemService("statusbar")
            if (statusBarService == null) {
                Timber.w("DeviceActionHandler: statusbar service unavailable")
                return false
            }
            val statusBarManagerClass = Class.forName("android.app.StatusBarManager")
            val method = statusBarManagerClass.getMethod(methodName)
            method.invoke(statusBarService)
            true
        }.onFailure {
            Timber.w(it, "DeviceActionHandler: %s failed", methodName)
        }.getOrDefault(false)
    }

    private companion object {
        // Settings.System.SCREEN_BRIGHTNESS is a 0..255 scale; max is full, normal is a mid-range default.
        private const val BRIGHTNESS_MAX_VALUE = 255
        private const val BRIGHTNESS_NORMAL_VALUE = 128
    }
}
