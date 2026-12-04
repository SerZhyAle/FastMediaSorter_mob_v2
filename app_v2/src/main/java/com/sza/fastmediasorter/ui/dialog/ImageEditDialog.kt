package com.sza.fastmediasorter.ui.dialog

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.databinding.DialogImageEditBinding
import com.sza.fastmediasorter.domain.usecase.AdjustImageUseCase
import com.sza.fastmediasorter.domain.usecase.ApplyImageFilterUseCase
import com.sza.fastmediasorter.domain.usecase.FlipImageUseCase
import com.sza.fastmediasorter.domain.usecase.NetworkImageEditUseCase
import com.sza.fastmediasorter.domain.usecase.NetworkImageEditUseCase.EditOperation
import com.sza.fastmediasorter.domain.usecase.RotateImageUseCase
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.player.helpers.ImageEditorFileNamer
import com.sza.fastmediasorter.util.image.ImageSaveBlock
import com.sza.fastmediasorter.util.image.ImageSavePlan
import com.sza.fastmediasorter.util.image.imageEditFailureText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Dialog for image editing operations:
 * - Rotation (90°, 180°, -90°)
 * - Flip (horizontal, vertical)
 * - Filters (grayscale, sepia, negative)
 * - Adjustments (brightness, contrast, saturation)
 * 
 * Supports both local and network (SMB/S/FTP) files
 */
class ImageEditDialog(
    context: Context,
    private val imagePath: String,
    private val rotateImageUseCase: RotateImageUseCase,
    private val flipImageUseCase: FlipImageUseCase,
    private val networkImageEditUseCase: NetworkImageEditUseCase,
    private val applyImageFilterUseCase: ApplyImageFilterUseCase,
    private val adjustImageUseCase: AdjustImageUseCase,
    private val onEditComplete: () -> Unit,
    private val onCopySaved: (String) -> Unit,
) : Dialog(context) {

    private val isNetworkImage = PathUtils.isNetworkPath(imagePath, includeCloud = false)

    private lateinit var binding: DialogImageEditBinding
    private var progressDialog: MaterialProgressDialog? = null
    
    // Coroutine scope tied to dialog lifecycle
    private val dialogJob = Job()
    private val dialogScope = CoroutineScope(Dispatchers.Main + dialogJob)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogImageEditBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val screenWidth = context.resources.displayMetrics.widthPixels
        val dialogWidth = (screenWidth * WIDTH_FRACTION_OF_SCREEN).toInt()
        window?.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT)

        setupUI()
        showSaveBlock()
    }

    private fun setupUI() {
        binding.apply {
            tvImagePath.text = imagePath
            
            // Rotation buttons
            btnRotateLeft.setOnClickListener {
                performRotation(-90f)  // Rotate counter-clockwise
            }
            
            btnRotate180.setOnClickListener {
                performRotation(180f)
            }
            
            btnRotateRight.setOnClickListener {
                performRotation(90f)  // Rotate clockwise
            }
            
            // Flip buttons
            btnFlipHorizontal.setOnClickListener {
                performFlip(FlipImageUseCase.FlipDirection.HORIZONTAL)
            }
            
            btnFlipVertical.setOnClickListener {
                performFlip(FlipImageUseCase.FlipDirection.VERTICAL)
            }
            
            // Filter buttons
            btnGrayscale.setOnClickListener {
                performFilter(ApplyImageFilterUseCase.FilterType.GRAYSCALE)
            }
            
            btnSepia.setOnClickListener {
                performFilter(ApplyImageFilterUseCase.FilterType.SEPIA)
            }
            
            btnNegative.setOnClickListener {
                performFilter(ApplyImageFilterUseCase.FilterType.NEGATIVE)
            }
            
            btnApplyAdjustments.setOnClickListener {
                performAdjustments()
            }
            
            // Close button
            btnClose.setOnClickListener {
                dismiss()
            }
        }
    }
    
    /** Shows, before anything is edited, why the result cannot replace this file. */
    private fun showSaveBlock() {
        dialogScope.launch {
            val block = withContext(Dispatchers.IO) { ImageSavePlan.blockFor(imagePath) } ?: return@launch
            binding.tvSaveBlock.setText(block.reason)
            binding.tvSaveBlock.isVisible = true
            if (block == ImageSaveBlock.MISSING) {
                setButtonsEnabled(false)
                binding.btnClose.isEnabled = true
            }
        }
    }

    private fun performFilter(filterType: ApplyImageFilterUseCase.FilterType) = runEdit(
        operation = EditOperation.Filter(filterType),
        progress = context.getString(R.string.progress_applying_filter),
        doneText = R.string.toast_filter_applied,
        failedText = R.string.toast_filter_failed,
    )

    private fun performAdjustments() = runEdit(
        operation = EditOperation.Adjust(
            AdjustImageUseCase.Adjustments(
                brightness = (binding.seekBrightness.progress - 100).toFloat(), // -100 to +100
                contrast = binding.seekContrast.progress / 100f, // 0.0 to 2.0
                saturation = binding.seekSaturation.progress / 100f, // 0.0 to 2.0
            )
        ),
        progress = context.getString(R.string.progress_applying_adjustments),
        doneText = R.string.toast_adjustments_applied,
        failedText = R.string.toast_adjustments_failed,
    )

    private fun performRotation(angle: Float) = runEdit(
        operation = EditOperation.Rotate(angle),
        progress = context.getString(R.string.progress_rotating_image),
        doneText = R.string.toast_image_rotated,
        failedText = R.string.toast_rotate_failed,
    )

    private fun performFlip(direction: FlipImageUseCase.FlipDirection) {
        val directionText = if (direction == FlipImageUseCase.FlipDirection.HORIZONTAL) "horizontally" else "vertically"
        runEdit(
            operation = EditOperation.Flip(direction),
            progress = context.getString(R.string.progress_flipping_image, directionText),
            doneText = R.string.toast_image_flipped,
            failedText = R.string.toast_flip_failed,
        )
    }

    private fun runEdit(
        operation: EditOperation,
        progress: String,
        @StringRes doneText: Int,
        @StringRes failedText: Int,
    ) {
        showProgress(progress)
        setButtonsEnabled(false)
        dialogScope.launch {
            val copyPath = withContext(Dispatchers.IO) { copyPathOrNull() }
            val result = if (isNetworkImage) {
                networkImageEditUseCase.execute(imagePath, operation, copyName = copyPath?.substringAfterLast('/'))
            } else {
                editLocally(operation, copyPath)
            }
            hideProgress()
            setButtonsEnabled(true)
            result.fold(
                onSuccess = {
                    Toast.makeText(context, doneText, Toast.LENGTH_SHORT).show()
                    if (copyPath == null) onEditComplete() else onCopySaved(copyPath)
                    dismiss()
                },
                onFailure = { error ->
                    Timber.e(error, "Image edit failed")
                    Toast.makeText(context, error.imageEditFailureText(context, failedText), Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    private suspend fun editLocally(operation: EditOperation, copyPath: String?): Result<Unit> = when (operation) {
        is EditOperation.Rotate ->
            rotateImageUseCase.execute(imagePath, operation.angle, outputPath = copyPath)

        is EditOperation.Flip ->
            flipImageUseCase.execute(imagePath, operation.direction, outputPath = copyPath)

        is EditOperation.Filter ->
            applyImageFilterUseCase.execute(imagePath, operation.filterType, outputPath = copyPath)

        is EditOperation.Adjust ->
            adjustImageUseCase.execute(imagePath, operation.adjustments, outputPath = copyPath)
    }

    /** Where the result goes when this file may not be overwritten; null edits it in place. */
    private fun copyPathOrNull(): String? {
        if (ImageSavePlan.blockFor(imagePath) == null) return null
        val name = ImageEditorFileNamer.buildName(
            baseName = imagePath.substringAfterLast('/').substringBeforeLast('.'),
            ext = ImageSavePlan.copyExtension(imagePath),
            operation = ImageEditorFileNamer.EDIT,
        )
        return if (isNetworkImage) {
            "${imagePath.substringBeforeLast('/')}/$name"
        } else {
            ImageSavePlan.copyTarget(File(imagePath), name).path
        }
    }
    private fun setButtonsEnabled(enabled: Boolean) {
        binding.apply {
            btnRotateLeft.isEnabled = enabled
            btnRotate180.isEnabled = enabled
            btnRotateRight.isEnabled = enabled
            btnFlipHorizontal.isEnabled = enabled
            btnFlipVertical.isEnabled = enabled
            btnGrayscale.isEnabled = enabled
            btnSepia.isEnabled = enabled
            btnNegative.isEnabled = enabled
            btnApplyAdjustments.isEnabled = enabled
            seekBrightness.isEnabled = enabled
            seekContrast.isEnabled = enabled
            seekSaturation.isEnabled = enabled
            btnClose.isEnabled = enabled
        }
    }

    private fun showProgress(message: String) {
        progressDialog = MaterialProgressDialog.show(context, null, message, true, false)
    }

    private fun hideProgress() {
        progressDialog?.dismiss()
        progressDialog = null
    }
    
    override fun onStart() {
        super.onStart()
        DialogHelpEntryManager.attach(this, "dialog_image_edit")
    }
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        dialogJob.cancel() // Cancel all running coroutines
        hideProgress()
    }

    private companion object {
        // A plain Dialog with no explicit window width falls back to the narrow platform dialog width,
        // which clipped the button labels.
        const val WIDTH_FRACTION_OF_SCREEN = 0.9
    }
}
