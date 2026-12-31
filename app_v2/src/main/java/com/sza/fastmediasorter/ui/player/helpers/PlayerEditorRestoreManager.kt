package com.sza.fastmediasorter.ui.player.helpers

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.domain.model.ImageEditPlan
import com.sza.fastmediasorter.domain.usecase.AdjustImageUseCase
import com.sza.fastmediasorter.domain.usecase.ApplyImageFilterUseCase.FilterType
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.utils.getEnumByName
import com.sza.fastmediasorter.utils.putEnumName
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Reopens the editor that was open when the host was destroyed with its process. The image edit dialog
 * is a plain Dialog and the text editor is a view toggle, so neither returns with the activity's saved
 * state. Typed text is not saved here: the text editor reads it back from its autosave draft.
 */
internal class PlayerEditorRestoreManager(private val activity: PlayerActivity) {

    fun saveState(outState: Bundle) {
        val imageEdit = if (
            activity.isDialogHelperInitialized && !activity.imageWriteConsentManager.hasPendingConsent()
        ) {
            activity.dialogHelper.pendingImageEdit()
        } else {
            null
        }
        if (imageEdit != null) {
            val (path, plan) = imageEdit
            outState.putString(KEY_IMAGE_PATH, path)
            outState.putBundle(KEY_IMAGE_PLAN, plan.toBundle())
        }
        if (activity._textViewerManager?.isEditorOpen() == true) {
            outState.putString(KEY_TEXT_PATH, activity.viewModel.state.value.currentFile?.path)
        }
    }

    /** Must run before the first file is loaded, so the text loader sees the request. */
    fun restoreState(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        savedInstanceState.getString(KEY_TEXT_PATH)?.let { path ->
            Timber.i("PlayerEditorRestoreManager: reopening the text editor")
            activity.textViewerManager.setAutoOpenEditMode(true, onlyForPath = path)
        }
        val imagePath = savedInstanceState.getString(KEY_IMAGE_PATH) ?: return
        reopenImageEditor(imagePath, savedInstanceState.getBundle(KEY_IMAGE_PLAN).toPlan())
    }

    private fun reopenImageEditor(path: String, plan: ImageEditPlan) {
        activity.lifecycleScope.launch {
            // The file list is reloaded after recreation; the file may be gone by now.
            val file = activity.viewModel.state.mapNotNull { it.currentFile }.first()
            if (file.path != path) return@launch
            Timber.i("PlayerEditorRestoreManager: reopening the image editor")
            activity.dialogHelper.showImageEditDialog(file, plan)
        }
    }

    private fun ImageEditPlan.toBundle() = Bundle().apply {
        putInt(KEY_ROTATION, rotationDegrees)
        putBoolean(KEY_FLIP_HORIZONTAL, flipHorizontal)
        putBoolean(KEY_FLIP_VERTICAL, flipVertical)
        putEnumName(KEY_FILTER, filter)
        putFloat(KEY_BRIGHTNESS, adjustments.brightness)
        putFloat(KEY_CONTRAST, adjustments.contrast)
        putFloat(KEY_SATURATION, adjustments.saturation)
    }

    private fun Bundle?.toPlan(): ImageEditPlan {
        if (this == null) return ImageEditPlan()
        val neutral = AdjustImageUseCase.Adjustments()
        return ImageEditPlan(
            rotationDegrees = getInt(KEY_ROTATION),
            flipHorizontal = getBoolean(KEY_FLIP_HORIZONTAL),
            flipVertical = getBoolean(KEY_FLIP_VERTICAL),
            filter = getEnumByName<FilterType>(KEY_FILTER),
            adjustments = AdjustImageUseCase.Adjustments(
                brightness = getFloat(KEY_BRIGHTNESS, neutral.brightness),
                contrast = getFloat(KEY_CONTRAST, neutral.contrast),
                saturation = getFloat(KEY_SATURATION, neutral.saturation),
            ),
        )
    }

    private companion object {
        const val KEY_IMAGE_PATH = "editor_restore_image_path"
        const val KEY_IMAGE_PLAN = "editor_restore_image_plan"
        const val KEY_TEXT_PATH = "editor_restore_text_path"
        const val KEY_ROTATION = "rotation"
        const val KEY_FLIP_HORIZONTAL = "flip_horizontal"
        const val KEY_FLIP_VERTICAL = "flip_vertical"
        const val KEY_FILTER = "filter"
        const val KEY_BRIGHTNESS = "brightness"
        const val KEY_CONTRAST = "contrast"
        const val KEY_SATURATION = "saturation"
    }
}
