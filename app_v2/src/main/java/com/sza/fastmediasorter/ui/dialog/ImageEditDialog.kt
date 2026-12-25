package com.sza.fastmediasorter.ui.dialog

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.databinding.DialogImageEditBinding
import com.sza.fastmediasorter.domain.model.ImageEditPlan
import com.sza.fastmediasorter.domain.usecase.AdjustImageUseCase
import com.sza.fastmediasorter.domain.usecase.ApplyImageEditPlanUseCase
import com.sza.fastmediasorter.domain.usecase.ApplyImageFilterUseCase.FilterType
import com.sza.fastmediasorter.domain.usecase.FlipImageUseCase
import com.sza.fastmediasorter.domain.usecase.NetworkImageEditUseCase
import com.sza.fastmediasorter.domain.usecase.NetworkImageEditUseCase.EditOperation
import com.sza.fastmediasorter.domain.usecase.NetworkImageEditUseCase.EditProgress
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.dialog.helpers.ImageEditPreviewManager
import com.sza.fastmediasorter.ui.player.helpers.ImageEditorFileNamer
import com.sza.fastmediasorter.ui.player.helpers.ImageWriteConsentManager
import com.sza.fastmediasorter.ui.player.helpers.WriteConsentKind
import com.sza.fastmediasorter.ui.player.helpers.WriteConsentRequest
import com.sza.fastmediasorter.util.image.ImageSaveBlock
import com.sza.fastmediasorter.util.image.ImageSavePlan
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import com.sza.fastmediasorter.util.image.SafImageDocumentTransport
import com.sza.fastmediasorter.util.image.imageEditFailureText
import com.sza.fastmediasorter.utils.SafHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import kotlin.math.roundToInt

/**
 * Dialog for image editing: rotation, flip, filters (grayscale, sepia, negative) and adjustments
 * (brightness, contrast, saturation). Every control changes a pending plan shown on a preview; the file
 * is written once, by Apply.
 *
 * Supports local files, network (SMB/S/FTP) files and document-tree files (`content://`, S5334)
 */
class ImageEditDialog(
    context: Context,
    private val imagePath: String,
    private val applyImageEditPlanUseCase: ApplyImageEditPlanUseCase,
    private val networkImageEditUseCase: NetworkImageEditUseCase,
    private val onEditComplete: () -> Unit,
    private val onCopySaved: (String) -> Unit,
    private val initialPlan: ImageEditPlan = ImageEditPlan(),
    private val writeConsentManager: ImageWriteConsentManager? = null,
) : Dialog(context) {

    private val isNetworkImage = PathUtils.isNetworkPath(imagePath, includeCloud = false)

    // A document URI is no file path: it is staged, edited and written back like a network file.
    private val isDocumentImage = SafHelper.isContentUri(imagePath)

    private lateinit var binding: DialogImageEditBinding
    private lateinit var preview: ImageEditPreviewManager
    private var progressDialog: MaterialProgressDialog? = null
    private var plan = initialPlan
    private var busy = false

    /** The edits chosen but not yet written; the host saves them across process death. */
    val pendingPlan: ImageEditPlan get() = plan
    private var editsAllowed = true

    // Coroutine scope tied to dialog lifecycle
    private val dialogJob = Job()
    private val dialogScope = CoroutineScope(Dispatchers.Main + dialogJob)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogImageEditBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val screenWidth = context.resources.displayMetrics.widthPixels
        val dialogWidth = (screenWidth * WIDTH_FRACTION_OF_SCREEN).toInt()
        // A bare Dialog draws the platform's square window; the rest of the app's dialogs are rounded.
        window?.setBackgroundDrawableResource(R.drawable.bg_rename_dialog)
        window?.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT)

        preview = ImageEditPreviewManager(binding.ivPreview, imagePath)
        setupUI()
        preview.load()
        restoreControls(initialPlan)
        showSaveBlock()
    }

    /** Sliders go first: each move rewrites the plan from all three, so the whole plan is assigned last. */
    private fun restoreControls(saved: ImageEditPlan) {
        if (!saved.isIdentity) {
            binding.seekBrightness.progress = saved.adjustments.brightness.roundToInt() + SLIDER_CENTER
            binding.seekContrast.progress = (saved.adjustments.contrast * SLIDER_SCALE).roundToInt()
            binding.seekSaturation.progress = (saved.adjustments.saturation * SLIDER_SCALE).roundToInt()
        }
        updatePlan(saved)
    }

    private fun setupUI() {
        binding.apply {
            tvImagePath.text = SafHelper.formatDisplayFileName(imagePath)

            btnRotateLeft.setOnClickListener { updatePlan(plan.rotatedBy(-QUARTER_TURN)) }
            btnRotate180.setOnClickListener { updatePlan(plan.rotatedBy(HALF_TURN)) }
            btnRotateRight.setOnClickListener { updatePlan(plan.rotatedBy(QUARTER_TURN)) }

            btnFlipHorizontal.setOnClickListener {
                updatePlan(plan.toggledFlip(FlipImageUseCase.FlipDirection.HORIZONTAL))
            }
            btnFlipVertical.setOnClickListener {
                updatePlan(plan.toggledFlip(FlipImageUseCase.FlipDirection.VERTICAL))
            }

            btnGrayscale.setOnClickListener { updatePlan(plan.withFilter(FilterType.GRAYSCALE)) }
            btnSepia.setOnClickListener { updatePlan(plan.withFilter(FilterType.SEPIA)) }
            btnNegative.setOnClickListener { updatePlan(plan.withFilter(FilterType.NEGATIVE)) }

            val sliderListener = object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    updatePlan(plan.copy(adjustments = readAdjustments()))
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            }
            seekBrightness.setOnSeekBarChangeListener(sliderListener)
            seekContrast.setOnSeekBarChangeListener(sliderListener)
            seekSaturation.setOnSeekBarChangeListener(sliderListener)

            btnReset.setOnClickListener { resetPlan() }
            btnApply.setOnClickListener { applyPlan() }
            btnClose.setOnClickListener { dismiss() }
        }
    }

    private fun readAdjustments() = AdjustImageUseCase.Adjustments(
        brightness = (binding.seekBrightness.progress - SLIDER_CENTER).toFloat(), // -100 to +100
        contrast = binding.seekContrast.progress / SLIDER_SCALE, // 0.0 to 2.0
        saturation = binding.seekSaturation.progress / SLIDER_SCALE, // 0.0 to 2.0
    )

    private fun updatePlan(newPlan: ImageEditPlan) {
        plan = newPlan
        preview.render(plan)
        syncControls()
    }

    private fun resetPlan() {
        val center = context.resources.getInteger(R.integer.seekbar_default_center)
        binding.seekBrightness.progress = center
        binding.seekContrast.progress = center
        binding.seekSaturation.progress = center
        updatePlan(ImageEditPlan())
    }

    /** Checked state mirrors the plan, so a toggle tapped twice reads as off again. */
    private fun syncControls() {
        binding.apply {
            btnFlipHorizontal.isChecked = plan.flipHorizontal
            btnFlipVertical.isChecked = plan.flipVertical
            btnGrayscale.isChecked = plan.filter == FilterType.GRAYSCALE
            btnSepia.isChecked = plan.filter == FilterType.SEPIA
            btnNegative.isChecked = plan.filter == FilterType.NEGATIVE
            val controlsEnabled = editsAllowed && !busy
            listOf(
                btnRotateLeft, btnRotate180, btnRotateRight, btnFlipHorizontal, btnFlipVertical,
                btnGrayscale, btnSepia, btnNegative, seekBrightness, seekContrast, seekSaturation,
            ).forEach { it.isEnabled = controlsEnabled }
            btnReset.isEnabled = controlsEnabled && !plan.isIdentity
            btnApply.isEnabled = controlsEnabled && !plan.isIdentity
            btnClose.isEnabled = !busy
        }
    }

    /** Shows, before anything is edited, why the result cannot replace this file. */
    private fun showSaveBlock() {
        dialogScope.launch {
            val block = withContext(Dispatchers.IO) { resolveSaveBlock() } ?: return@launch
            binding.tvSaveBlock.setText(block.reason)
            binding.tvSaveBlock.isVisible = true
            if (block == ImageSaveBlock.MISSING) {
                editsAllowed = false
                syncControls()
            }
        }
    }

    private fun resolveSaveBlock(): ImageSaveBlock? =
        if (writeConsentManager != null) {
            ImageSavePlan.blockFor(
                context,
                imagePath
            )
        } else {
            ImageSavePlan.blockFor(imagePath)
        }

    private fun applyPlan() {
        val pending = plan
        if (pending.isIdentity) return
        showProgress(context.getString(R.string.progress_applying_image_edits))
        busy = true
        syncControls()
        dialogScope.launch {
            val copyPath = withContext(applyImageEditPlanUseCase.ioDispatcher) { copyPathOrNull() }
            val canUseWriteConsent = copyPath == null && !isNetworkImage && !isDocumentImage
            if (canUseWriteConsent && writeConsentManager != null) {
                val consentUri = withContext(applyImageEditPlanUseCase.ioDispatcher) {
                    MediaStoreWriteConsent.findConsentUriIfNeeded(context, imagePath)
                }
                if (consentUri != null) {
                    applyWithWriteConsent(pending, consentUri, writeConsentManager)
                    return@launch
                }
            }
            var savedCopyPath: String? = null
            val result = if (isNetworkImage || isDocumentImage) {
                networkImageEditUseCase.execute(
                    imagePath,
                    EditOperation.Plan(pending),
                    progressCallback = { if (it is EditProgress.CopySaved) savedCopyPath = it.path },
                    copyName = copyPath?.substringAfterLast('/'),
                )
            } else {
                applyImageEditPlanUseCase.execute(imagePath, pending, outputPath = copyPath)
            }
            hideProgress()
            busy = false
            syncControls()
            result.fold(
                onSuccess = {
                    // A copy leaves the shown image unchanged, so "applied" would mislead; the host names the new file.
                    if (copyPath == null) {
                        Toast.makeText(context, R.string.toast_image_edits_applied, Toast.LENGTH_SHORT).show()
                        onEditComplete()
                    } else {
                        onCopySaved(savedCopyPath ?: copyPath)
                    }
                    dismiss()
                },
                onFailure = { error ->
                    Timber.e(error, "Image edit failed")
                    val text = error.imageEditFailureText(context, R.string.toast_image_edits_failed)
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    private suspend fun applyWithWriteConsent(
        pending: ImageEditPlan,
        consentUri: android.net.Uri,
        consentManager: ImageWriteConsentManager,
    ) {
        val stagedFile = withContext(applyImageEditPlanUseCase.ioDispatcher) {
            File.createTempFile(STAGE_FILE_PREFIX, ".${ImageSavePlan.copyExtension(imagePath)}", context.cacheDir)
        }
        val result = applyImageEditPlanUseCase.execute(
            imagePath = imagePath,
            plan = pending,
            recordStats = false,
            outputPath = stagedFile.path,
        )
        hideProgress()
        busy = false
        syncControls()
        result.fold(
            onSuccess = {
                consentManager.requestWriteConsent(
                    WriteConsentRequest(
                        kind = WriteConsentKind.IMAGE_EDIT,
                        sourcePath = imagePath,
                        sourceName = imagePath.substringAfterLast('/'),
                        targetUri = consentUri,
                        stagedSourceFile = stagedFile,
                    ),
                )
            },
            onFailure = { error ->
                if (stagedFile.exists() && !stagedFile.delete()) {
                    Timber.w("Failed to delete staged image edit %s", stagedFile.path)
                }
                Timber.e(error, "Image edit failed")
                val text = error.imageEditFailureText(context, R.string.toast_image_edits_failed)
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            },
        )
    }

    /**
     * Where the result goes when this file may not be overwritten; null edits it in place. A document
     * image has no path to name: the bare name is returned and the use case reports the written URI.
     */
    private fun copyPathOrNull(): String? {
        if (resolveSaveBlock() == null) return null
        val sourceName = if (isDocumentImage) {
            SafImageDocumentTransport(context).displayName(imagePath)
        } else {
            imagePath.substringAfterLast('/')
        }
        val name = ImageEditorFileNamer.buildName(
            baseName = sourceName.substringBeforeLast('.'),
            ext = ImageSavePlan.copyExtension(imagePath),
            operation = ImageEditorFileNamer.EDIT,
        )
        return when {
            isDocumentImage -> name
            isNetworkImage -> "${imagePath.substringBeforeLast('/')}/$name"
            else -> ImageSavePlan.copyTarget(File(imagePath), name).path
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
        if (::preview.isInitialized) preview.release()
    }

    private companion object {
        // A plain Dialog with no explicit window width falls back to the narrow platform dialog width,
        // which clipped the button labels.
        const val WIDTH_FRACTION_OF_SCREEN = 0.9
        const val QUARTER_TURN = 90
        const val HALF_TURN = 180
        const val SLIDER_CENTER = 100
        const val SLIDER_SCALE = 100f
        const val STAGE_FILE_PREFIX = "image_edit_stage_"
    }
}
