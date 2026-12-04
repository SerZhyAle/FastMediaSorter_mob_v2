package com.sza.fastmediasorter.ui.player.helpers

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.TransitionDrawable
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.load.resource.gif.GifDrawable
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.ui.player.PlayerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Manages image translation (OCR + translation overlay) in the player.
 * Handles stop/start translation, bitmap extraction, and Google Lens-style overlay.
 * Extracted from PlayerActivity to reduce its size.
 */
class PlayerImageTranslationManager(
    private val activity: PlayerActivity
) {
    private var translationJob: Job? = null

    fun stopTranslation() {
        translationJob?.cancel()
        val safeViews = activity.safeViews
        val binding = activity.activityBinding
        safeViews.translationOverlay.isVisible = false
        safeViews.translationOverlayBackground.isVisible = false
        binding.translationLensOverlay.isVisible = false
        binding.translationLensOverlay.clear()
        activity.loadingIndicatorCoordinator.hide(LoadingSource.TRANSLATION)

        if (binding.photoView.isVisible) {
            binding.photoView.setOnMatrixChangeListener(null)
        }

        tintTranslateButtons(active = false)
        safeViews.btnTranslationFontDecrease?.visibility = View.GONE
        safeViews.btnTranslationFontIncrease?.visibility = View.GONE
        Timber.d("Translation stopped and overlays hidden")
    }

    fun translateCurrentImage() {
        val currentFile = activity.viewModel.state.value.currentFile
        val binding = activity.activityBinding
        val safeViews = activity.safeViews

        if (currentFile?.type != MediaType.IMAGE && currentFile?.type != MediaType.GIF) {
            binding.btnTranslateImageCmd.visibility = View.GONE
            activity.showError(activity.getString(R.string.ocr_images_only))
            return
        }

        val isCurrentlyVisible = safeViews.translationOverlay.isVisible || binding.translationLensOverlay.isVisible
        if (isCurrentlyVisible) {
            stopTranslation()
            return
        }

        translationJob?.cancel()

        val displayBitmap = when {
            binding.photoView.isVisible ->
                extractBitmapFromDrawable(binding.photoView.drawable, "photoView")
            binding.imageView.isVisible ->
                extractBitmapFromDrawable(binding.imageView.drawable, "imageView")
            else -> {
                Timber.w(
                    "translateCurrentImage: No image view is visible " +
                        "(photoView=${binding.photoView.isVisible}, " +
                        "imageView=${binding.imageView.isVisible})"
                )
                null
            }
        }

        if (displayBitmap == null) {
            activity.showError(activity.getString(R.string.ocr_extract_image_failed))
            return
        }

        tintTranslateButtons(active = true)
        activity.loadingIndicatorCoordinator.show(LoadingSource.TRANSLATION)

        val viewWidth = if (binding.photoView.isVisible) binding.photoView.width else binding.imageView.width
        val viewHeight = if (binding.photoView.isVisible) binding.photoView.height else binding.imageView.height

        val displayRect = if (binding.photoView.isVisible) binding.photoView.displayRect else null

        translationJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val bitmap = OcrInputBitmapLoader.load(activity, currentFile, displayBitmap)
                val settings = activity.playerHostFactory.settingsRepository.getSettings().first()
                val sourceLang = TranslationManager.languageCodeToMLKit(settings.translationSourceLanguage)
                val targetLang = TranslationManager.languageCodeToMLKit(settings.translationTargetLanguage)
                val useLensStyle = settings.translationLensStyle

                if (useLensStyle) {
                    val lensHelper = GoogleLensTranslationHelper(
                        binding.translationLensOverlay,
                        activity.translationManager,
                        TranslationManager.languageCodeToMLKit(settings.effectiveOcrLanguage())
                    )
                    lensHelper.translateBitmap(
                        bitmap = bitmap,
                        sourceLang = sourceLang,
                        targetLang = targetLang,
                        viewWidth = viewWidth,
                        viewHeight = viewHeight,
                        displayRect = displayRect,
                        onSuccess = { _ ->
                            activity.loadingIndicatorCoordinator.hide(LoadingSource.TRANSLATION)
                            safeViews.translationOverlay.isVisible = false
                            if (binding.photoView.isVisible) {
                                binding.photoView.setOnMatrixChangeListener { rect ->
                                    binding.translationLensOverlay.updateImageDisplayRect(rect)
                                }
                                binding.photoView.displayRect?.let { rect ->
                                    binding.translationLensOverlay.updateImageDisplayRect(rect)
                                }
                            }
                            safeViews.btnTranslationFontDecrease?.visibility = View.VISIBLE
                            safeViews.btnTranslationFontIncrease?.visibility = View.VISIBLE
                        },
                        onEmpty = {
                            activity.loadingIndicatorCoordinator.hide(LoadingSource.TRANSLATION)
                            tintTranslateButtons(active = false)
                            safeViews.btnTranslationFontDecrease?.visibility = View.GONE
                            safeViews.btnTranslationFontIncrease?.visibility = View.GONE
                            // A refusal, missing engine or missing pack already told the user why and what to change.
                            if (!activity.translationManager.recognition.lastFailureExplained) {
                                activity.showError(activity.getString(R.string.translation_no_text_found))
                            }
                        },
                        onError = { message ->
                            activity.loadingIndicatorCoordinator.hide(LoadingSource.TRANSLATION)
                            tintTranslateButtons(active = false)
                            Timber.w("PlayerImageTranslationManager: Lens translation failed: $message")
                            activity.showError(activity.getString(R.string.translation_error))
                        }
                    )
                } else {
                    val result = activity.translationManager.recognizeAndTranslate(
                        bitmap = bitmap,
                        sourceLang = sourceLang,
                        targetLang = targetLang,
                        ocrLang = TranslationManager.languageCodeToMLKit(settings.effectiveOcrLanguage())
                    )
                    withContext(Dispatchers.Main) {
                        activity.loadingIndicatorCoordinator.hide(LoadingSource.TRANSLATION)
                        if (result != null) {
                            val (_, translated) = result
                            if (activity._textViewerManager != null) {
                                activity.textViewerManager.displayTranslatedText(translated)
                            }
                            binding.translationLensOverlay.isVisible = false
                            safeViews.btnTranslationFontDecrease?.visibility = View.GONE
                            safeViews.btnTranslationFontIncrease?.visibility = View.GONE
                        } else {
                            tintTranslateButtons(active = false)
                            safeViews.btnTranslationFontDecrease?.visibility = View.GONE
                            safeViews.btnTranslationFontIncrease?.visibility = View.GONE
                            if (!activity.translationManager.recognition.lastFailureExplained) {
                                activity.showError(activity.getString(R.string.translation_no_text_found))
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                withContext(Dispatchers.Main) {
                    activity.loadingIndicatorCoordinator.hide(LoadingSource.TRANSLATION)
                    stopTranslation()
                    activity.showError(activity.getString(R.string.translation_error))
                }
            } finally {
                withContext(Dispatchers.Main + NonCancellable) {
                    activity.loadingIndicatorCoordinator.hide(LoadingSource.TRANSLATION)
                }
            }
        }
    }

    private fun extractBitmapFromDrawable(drawable: Drawable?, source: String): Bitmap? {
        if (drawable == null) {
            Timber.d("extractBitmapFromDrawable: drawable is null ($source)")
            return null
        }
        return when (drawable) {
            is BitmapDrawable -> {
                Timber.d("extractBitmapFromDrawable: BitmapDrawable ($source)")
                drawable.bitmap
            }
            is GifDrawable -> {
                Timber.d("extractBitmapFromDrawable: GifDrawable - extracting current frame ($source)")
                val width = drawable.intrinsicWidth
                val height = drawable.intrinsicHeight
                if (width <= 0 || height <= 0) return null
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, width, height)
                drawable.draw(canvas)
                bitmap
            }
            is TransitionDrawable -> {
                Timber.d("extractBitmapFromDrawable: TransitionDrawable with ${drawable.numberOfLayers} layers ($source)")
                val lastLayer = drawable.getDrawable(drawable.numberOfLayers - 1)
                extractBitmapFromDrawable(lastLayer, "$source/transitionLayer")
            }
            else -> {
                Timber.d("extractBitmapFromDrawable: fallback rendering ${drawable.javaClass.simpleName} ($source)")
                val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: return null
                val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: return null
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, width, height)
                drawable.draw(canvas)
                bitmap
            }
        }
    }

    /**
     * A running translation takes the theme's error role on both buttons (ICON-RENDER rule 2). Idle, the
     * command button returns to the tint selector of the top panel, which stays dark in both themes; the
     * overlay content colour is black at night and hid the icon there. The deprecated floating button
     * keeps the overlay content colour because its background is not the top panel.
     */
    private fun tintTranslateButtons(active: Boolean) {
        val button = activity.safeViews.btnTranslateImage
        val commandButton = activity.activityBinding.btnTranslateImageCmd
        if (active) {
            val tint = ColorStateList.valueOf(MaterialColors.getColor(button, androidx.appcompat.R.attr.colorError))
            button.imageTintList = tint
            commandButton.imageTintList = tint
        } else {
            button.imageTintList =
                ColorStateList.valueOf(ContextCompat.getColor(button.context, R.color.player_overlay_on_primary))
            commandButton.imageTintList =
                ContextCompat.getColorStateList(commandButton.context, R.color.selector_player_button_tint)
        }
    }
}
