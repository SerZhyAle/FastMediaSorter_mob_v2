package com.sza.fastmediasorter.ui.compare.helpers

import android.content.Context
import android.graphics.drawable.Drawable
import com.bumptech.glide.Glide
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.bumptech.glide.load.resource.gif.GifDrawable
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.signature.ObjectKey
import com.github.chrisbanes.photoview.PhotoView
import com.sza.fastmediasorter.core.util.AnimationPolicy
import com.sza.fastmediasorter.core.util.MemoryTier
import com.sza.fastmediasorter.di.memoryPressureDecodeFormatResolver
import com.sza.fastmediasorter.domain.compare.CompareImageRequest
import timber.log.Timber

/**
 * Loads local, network, and cloud images into compare panes with memory-tier resolution bounds
 * so two concurrent high-resolution photos stay within safe memory budgets.
 */
class PhotoCompareImageLoader(
    private val context: Context,
) {
    private val memoryTier = MemoryTier.detect(context)
    private val decodeFormatResolver by lazy { context.memoryPressureDecodeFormatResolver() }

    fun load(
        targetView: PhotoView,
        request: CompareImageRequest,
        onLoadStarted: () -> Unit,
        onLoaded: (width: Int?, height: Int?) -> Unit,
        onLoadFailed: () -> Unit,
    ) {
        onLoadStarted()
        val maxDimension = if (memoryTier == MemoryTier.LOW) LOW_TIER_MAX_DIM_PX else DEFAULT_MAX_DIM_PX
        val cacheStrategy = if (request.isRemote) DiskCacheStrategy.ALL else DiskCacheStrategy.AUTOMATIC

        if (request.isGif) {
            loadGif(targetView, request, maxDimension, cacheStrategy, onLoaded, onLoadFailed)
        } else {
            loadStill(targetView, request, maxDimension, cacheStrategy, onLoaded, onLoadFailed)
        }
    }

    fun clear(firstView: PhotoView, secondView: PhotoView) {
        val appContext = context.applicationContext
        Glide.with(appContext).clear(firstView)
        Glide.with(appContext).clear(secondView)
    }

    private fun loadStill(
        targetView: PhotoView,
        request: CompareImageRequest,
        maxDimension: Int,
        cacheStrategy: DiskCacheStrategy,
        onLoaded: (width: Int?, height: Int?) -> Unit,
        onLoadFailed: () -> Unit,
    ) {
        var builder = Glide.with(context)
            .load(request.glideModel)
            .signature(ObjectKey(request.cacheKey))
            .diskCacheStrategy(cacheStrategy)
            .format(decodeFormatResolver.decodeFormat())
            .override(maxDimension, maxDimension)
            .priority(Priority.HIGH)

        if (memoryTier == MemoryTier.LOW || !AnimationPolicy.isAnimationAllowed) {
            builder = builder.dontAnimate()
        } else {
            builder = builder.transition(DrawableTransitionOptions.withCrossFade(CROSSFADE_MS))
        }

        val fallback = request.fallbackThumbnailModel
        if (fallback != null) {
            val thumbBuilder = Glide.with(context)
                .load(fallback)
                .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
                .priority(Priority.LOW)
            builder = builder.thumbnail(thumbBuilder)
        }

        builder
            .listener(createDrawableListener(request.cacheKey, onLoaded, onLoadFailed))
            .into(targetView)
    }

    private fun loadGif(
        targetView: PhotoView,
        request: CompareImageRequest,
        maxDimension: Int,
        cacheStrategy: DiskCacheStrategy,
        onLoaded: (width: Int?, height: Int?) -> Unit,
        onLoadFailed: () -> Unit,
    ) {
        Glide.with(context)
            .asGif()
            .load(request.glideModel)
            .signature(ObjectKey(request.cacheKey))
            .diskCacheStrategy(cacheStrategy)
            .override(maxDimension, maxDimension)
            .priority(Priority.HIGH)
            .listener(createGifListener(request.cacheKey, onLoaded, onLoadFailed))
            .into(targetView)
    }

    private fun createDrawableListener(
        cacheKey: String,
        onLoaded: (width: Int?, height: Int?) -> Unit,
        onLoadFailed: () -> Unit,
    ): RequestListener<Drawable> = object : RequestListener<Drawable> {
        override fun onLoadFailed(
            e: GlideException?,
            model: Any?,
            target: Target<Drawable>,
            isFirstResource: Boolean,
        ): Boolean {
            Timber.w(e, "PhotoCompareImageLoader: load failed for %s", cacheKey)
            onLoadFailed()
            return false
        }

        override fun onResourceReady(
            resource: Drawable,
            model: Any,
            target: Target<Drawable>?,
            dataSource: DataSource,
            isFirstResource: Boolean,
        ): Boolean {
            val width = resource.intrinsicWidth.takeIf { it > 0 }
            val height = resource.intrinsicHeight.takeIf { it > 0 }
            onLoaded(width, height)
            return false
        }
    }

    private fun createGifListener(
        cacheKey: String,
        onLoaded: (width: Int?, height: Int?) -> Unit,
        onLoadFailed: () -> Unit,
    ): RequestListener<GifDrawable> = object : RequestListener<GifDrawable> {
        override fun onLoadFailed(
            e: GlideException?,
            model: Any?,
            target: Target<GifDrawable>,
            isFirstResource: Boolean,
        ): Boolean {
            Timber.w(e, "PhotoCompareImageLoader: gif load failed for %s", cacheKey)
            onLoadFailed()
            return false
        }

        override fun onResourceReady(
            resource: GifDrawable,
            model: Any,
            target: Target<GifDrawable>?,
            dataSource: DataSource,
            isFirstResource: Boolean,
        ): Boolean {
            val width = resource.intrinsicWidth.takeIf { it > 0 }
            val height = resource.intrinsicHeight.takeIf { it > 0 }
            onLoaded(width, height)
            return false
        }
    }

    private companion object {
        const val LOW_TIER_MAX_DIM_PX = 1280
        const val DEFAULT_MAX_DIM_PX = 2048
        const val CROSSFADE_MS = 120
    }
}
