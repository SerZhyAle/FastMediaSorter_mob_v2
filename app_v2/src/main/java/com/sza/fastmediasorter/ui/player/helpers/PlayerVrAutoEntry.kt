package com.sza.fastmediasorter.ui.player.helpers

import android.content.Intent
import com.sza.fastmediasorter.domain.model.StereoMode

/**
 * Remembers which files already took their one automatic trip into the headset view.
 *
 * The list lives on the Activity intent: the system hands the same intent to a recreated player, so
 * a resized panel does not throw the viewer back into the headset after EXIT.
 */
internal class PlayerVrAutoEntry(private val intentProvider: () -> Intent) {

    fun markHandled(path: String) {
        val handled = handledPaths()
        if (path in handled) return
        intentProvider().putStringArrayListExtra(EXTRA_HANDLED_PATHS, ArrayList(handled + path))
    }

    /**
     * True once per path, for a file whose own detection says it is 3D. The effective mode is asked
     * too so that a remembered or manual flat choice wins over the detector.
     */
    fun claim(path: String, detected: StereoMode, effective: StereoMode): Boolean {
        val isThreeDimensional = detected.needsImmersive() && effective.needsImmersive()
        if (!isThreeDimensional || path in handledPaths()) return false
        markHandled(path)
        return true
    }

    private fun handledPaths(): List<String> =
        intentProvider().getStringArrayListExtra(EXTRA_HANDLED_PATHS).orEmpty()

    private fun StereoMode.needsImmersive(): Boolean = isStereoscopic() || isSpherical()

    private companion object {
        const val EXTRA_HANDLED_PATHS = "vr_auto_entry_handled_paths"
    }
}
