package com.sza.fastmediasorter.ui.player.contracts

import android.graphics.Bitmap
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.LifecycleCoroutineScope
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.ui.player.helpers.ImageWriteConsentManager

/**
 * S0393: binding-agnostic seam that type-specific action delegates (crop, draw, ..) consume instead
 * of `PlayerActivity`/`ActivityPlayerUnifiedBinding`. Both the in-app player and the standalone hosts
 * implement it, so an action is wired once rather than re-glued per host (S0392 ROADMAP R0, blocker B1).
 *
 * Keep this surface minimal: add a member only when a real action needs it, and prefer expressing
 * host-specific behaviour (e.g. navigate-after-save vs toast-after-save) as a hook the host overrides,
 * not as an `if standalone` inside the delegate.
 */
interface PlayerActionHost {

    /** Dialog/inflater/lifecycle host. */
    val hostActivity: AppCompatActivity

    /** Coroutine scope tied to the host lifecycle. */
    val hostScope: LifecycleCoroutineScope

    /** File the action operates on, or null when nothing is open. */
    val actionCurrentFile: MediaFile?

    /** Owning resource when a resource context exists (in-app); null for a single external file. */
    val actionCurrentResource: MediaResource?

    /** Container an action mounts its overlay into (the media content area). */
    val overlayMountTarget: ViewGroup

    /** The image surface used as a crop pinch-passthrough target. */
    val imagePinchTarget: View

    /**
     * Hook fired before the crop overlay mounts. The overlay maps its selection through the live
     * on-screen image rect ([imageDisplayRect]), so the zoomable pinch target must KEEP its current
     * zoom/pan - resetting it here would crop the fit-to-view image instead of what the user sees.
     * Default is a no-op; the in-app host overrides only to normalize its non-zoomable secondary
     * `imageView` surface, whose crop still uses the legacy full-view mapping.
     */
    fun prepareImageSurfacesForCrop() {
        // No-op by default: preserve the pinch target's zoom/pan so the crop is WYSIWYG.
    }

    /** Current on-screen image rectangle (for overlay-to-image mapping). */
    fun imageDisplayRect(): RectF

    /** Base bitmap currently displayed, for merge operations (draw); null if unavailable. */
    val displayedBitmap: Bitmap?

    /** Re-decode the current file in place after it was overwritten (crop/draw in-place save). */
    fun reloadCurrentImageInPlace()

    /**
     * Fired when the crop overlay is dismissed without applying a crop. Lets a host drop a pending
     * post-crop action (e.g. crop-then-share) on cancel. Default no-op for hosts that do not chain one.
     */
    fun onCropFlowCancelled() {}

    /**
     * A new file was saved into the current folder (crop-to-file / compress / draw save-as).
     * In-app navigates to it; a single-file host typically just confirms with a toast.
     */
    fun onFileSavedInFolder(savedPath: String)

    /** Coordinates Android 11+ MediaStore write-consent requests when the host supports them. */
    val imageWriteConsentManager: ImageWriteConsentManager? get() = null

    /** Captures host-level share chaining state before launching an external write-consent dialog. */
    fun isPendingShareAfterCrop(): Boolean = false

    /** Restores host-level share chaining state when the write-consent result returns. */
    fun restorePendingShareAfterCrop(pending: Boolean) {}
}
