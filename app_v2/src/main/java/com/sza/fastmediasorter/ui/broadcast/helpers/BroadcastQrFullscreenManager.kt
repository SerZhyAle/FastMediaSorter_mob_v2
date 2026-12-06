package com.sza.fastmediasorter.ui.broadcast.helpers

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.zxing.WriterException
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.companionimport.qr.QrCodeEncoder
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.math.min

/**
 * The broadcast QR code across the whole shorter side of the display, so a viewer can scan it from
 * across the room. One tap, or Back, returns to the control screen.
 */
class BroadcastQrFullscreenManager {

    private var dialog: Dialog? = null
    private var imageView: ImageView? = null
    private var shownPayload: String? = null
    private var renderJob: Job? = null

    fun show(activity: AppCompatActivity, payload: String) {
        if (dialog?.isShowing == true) return
        val image = ImageView(activity).apply {
            // The quiet zone and the dark modules need a light field in every theme to scan.
            setBackgroundColor(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = activity.getString(R.string.broadcast_share_qr_fullscreen_cd)
            isFocusable = true
            setOnClickListener { dismiss() }
        }
        val fullscreen = Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen).apply {
            setContentView(
                image,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            window?.let { window ->
                window.attributes = window.attributes.apply {
                    screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
                }
            }
            setOnDismissListener { forget() }
        }
        imageView = image
        dialog = fullscreen
        if (fullscreen.showBoundTo(activity) == null) {
            forget()
            return
        }
        image.requestFocus()
        render(activity, payload)
    }

    /** A mode switch re-issues the link, so an open code follows it instead of showing the dead one. */
    fun update(activity: AppCompatActivity, payload: String) {
        if (dialog?.isShowing == true && payload != shownPayload) render(activity, payload)
    }

    fun dismiss() {
        dialog?.dismiss()
        forget()
    }

    private fun forget() {
        renderJob?.cancel()
        renderJob = null
        dialog = null
        imageView = null
        shownPayload = null
    }

    private fun render(activity: AppCompatActivity, payload: String) {
        val targetDialog = dialog ?: return
        val targetImage = imageView ?: return
        val metrics = activity.resources.displayMetrics
        val sizePx = min(metrics.widthPixels, metrics.heightPixels)
        renderJob?.cancel()
        renderJob = activity.lifecycleScope.launch {
            val bitmap = encodeOrNull(payload, sizePx)
            if (dialog !== targetDialog || imageView !== targetImage) return@launch
            if (bitmap == null) {
                dismiss()
            } else {
                targetImage.setImageBitmap(bitmap)
                shownPayload = payload
            }
        }
    }

    private suspend fun encodeOrNull(payload: String, sizePx: Int): Bitmap? = try {
        QrCodeEncoder.encodeOffMain(payload, sizePx)
    } catch (e: WriterException) {
        Timber.w(e, "Full-screen broadcast QR could not be encoded")
        null
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "Full-screen broadcast QR got an unusable payload")
        null
    }
}
