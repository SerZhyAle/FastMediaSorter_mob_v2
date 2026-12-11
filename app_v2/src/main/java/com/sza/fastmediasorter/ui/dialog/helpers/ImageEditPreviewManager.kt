package com.sza.fastmediasorter.ui.dialog.helpers

import android.graphics.Bitmap
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.Drawable
import android.net.Uri
import android.widget.ImageView
import androidx.core.view.isVisible
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.data.network.glide.NetworkFileData
import com.sza.fastmediasorter.domain.model.ImageEditPlan
import com.sza.fastmediasorter.domain.usecase.AdjustImageUseCase
import com.sza.fastmediasorter.domain.usecase.ApplyImageEditPlanUseCase
import com.sza.fastmediasorter.util.image.ImageEditColorMatrices
import com.sza.fastmediasorter.utils.SafHelper
import timber.log.Timber
import java.io.File

/**
 * Draws a pending [ImageEditPlan] on a downscaled copy of the image in the edit dialog, without touching
 * the file. Geometry goes through the same render as the save; colour is the same matrix set as an
 * ImageView filter, so a slider move costs no bitmap work.
 */
class ImageEditPreviewManager(
    private val imageView: ImageView,
    private val imagePath: String,
) {
    private var source: Bitmap? = null
    private var shown: Bitmap? = null
    private var geometry: ImageEditPlan? = null
    private var plan = ImageEditPlan()

    private val target = object : CustomTarget<Bitmap>(PREVIEW_MAX_PX, PREVIEW_MAX_PX) {
        override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
            source = resource
            geometry = null
            render(plan)
        }

        override fun onLoadCleared(placeholder: Drawable?) {
            imageView.setImageDrawable(null)
            dropShown()
            source = null
        }

        override fun onLoadFailed(errorDrawable: Drawable?) {
            // The edits still work without a preview; hiding the empty frame keeps the controls in reach.
            Timber.w("Image edit preview could not be loaded")
            imageView.isVisible = false
        }
    }

    fun load() {
        // No cache: after an in-place edit a cached frame would show the image as it was before.
        Glide.with(imageView.context.applicationContext)
            .asBitmap()
            .load(model())
            .downsample(DownsampleStrategy.FIT_CENTER)
            .diskCacheStrategy(DiskCacheStrategy.NONE)
            .skipMemoryCache(true)
            .into(target)
    }

    fun render(newPlan: ImageEditPlan) {
        plan = newPlan
        val src = source ?: return
        val newGeometry = newPlan.copy(filter = null, adjustments = AdjustImageUseCase.Adjustments())
        if (newGeometry != geometry) {
            val rendered = ApplyImageEditPlanUseCase.render(src, newGeometry)
            imageView.setImageBitmap(rendered)
            dropShown()
            if (rendered !== src) shown = rendered
            geometry = newGeometry
        }
        imageView.colorFilter = ImageEditColorMatrices.forPlan(newPlan)?.let(::ColorMatrixColorFilter)
    }

    fun release() {
        Glide.with(imageView.context.applicationContext).clear(target)
    }

    private fun dropShown() {
        shown?.recycle()
        shown = null
    }

    private fun model(): Any = when {
        SafHelper.isContentUri(imagePath) -> Uri.parse(imagePath)
        // Without a credentials id the loader finds the account by the resource path.
        PathUtils.isNetworkPath(imagePath, includeCloud = false) ->
            NetworkFileData(path = imagePath, loadFullImage = true, highPriority = true)
        else -> File(imagePath)
    }

    private companion object {
        // Large enough for a sharp dialog preview, small enough that a re-render on a tap is instant.
        const val PREVIEW_MAX_PX = 1024
    }
}
