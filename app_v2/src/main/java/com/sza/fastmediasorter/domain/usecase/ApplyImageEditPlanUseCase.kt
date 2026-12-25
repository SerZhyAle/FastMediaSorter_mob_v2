package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.domain.model.ImageEditPlan
import com.sza.fastmediasorter.domain.stats.EditKind
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.util.image.ImageEditColorMatrices
import com.sza.fastmediasorter.util.image.ImageFileEditor
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

/**
 * Writes a whole [ImageEditPlan] in one decode and one encode, so a chain of edits loses quality once,
 * not once per edit. The dialog preview draws the same plan through [render] on a downscaled copy, which
 * keeps preview and file alike.
 */
class ApplyImageEditPlanUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val statsSink: StatsSink,
    @IoDispatcher internal val ioDispatcher: CoroutineDispatcher,
) {

    /**
     * @param recordStats false when NetworkImageEditUseCase counts the edit after its upload lands.
     * @param outputPath where to write the result; null replaces [imagePath].
     */
    suspend fun execute(
        imagePath: String,
        plan: ImageEditPlan,
        recordStats: Boolean = true,
        outputPath: String? = null,
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            val file = File(imagePath)
            ImageFileEditor.edit(file, outputPath?.let(::File) ?: file, "plan") { upright -> render(upright, plan) }
            MediaStoreNotifier.notifyFile(context, outputPath ?: imagePath, "modification")
            if (recordStats) statsSink.record(StatsEvent.Edit(EditKind.IMAGE_EDIT))
            Result.success(Unit)
        } catch (e: OutOfMemoryError) {
            // An Error, not an Exception: without this arm a large photo crashes the caller.
            Timber.e(e, "Out of memory applying image edit plan: $imagePath")
            Result.failure(e)
        } catch (e: IOException) {
            Timber.e(e, "Failed to apply image edit plan: $imagePath")
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            // Bitmap.createBitmap rejects a source it cannot transform; the file keeps its bytes.
            Timber.e(e, "Failed to apply image edit plan: $imagePath")
            Result.failure(e)
        }
    }

    fun recordEditStat() {
        statsSink.record(StatsEvent.Edit(EditKind.IMAGE_EDIT))
    }

    companion object {
        /**
         * [source] with the plan's geometry, then its colour. Intermediate bitmaps are recycled; [source]
         * is not, and may be the returned bitmap when the plan is the identity.
         */
        fun render(source: Bitmap, plan: ImageEditPlan): Bitmap {
            val matrix = plan.geometryMatrix(source.width, source.height)
            val turned = if (matrix.isIdentity) {
                source
            } else {
                Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            }
            val colour = ImageEditColorMatrices.forPlan(plan) ?: return turned
            val coloured = ImageEditColorMatrices.draw(turned, colour)
            if (turned !== source) turned.recycle()
            return coloured
        }

        private fun ImageEditPlan.geometryMatrix(width: Int, height: Int): Matrix = Matrix().apply {
            if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
            val scaleX = if (flipHorizontal) -1f else 1f
            val scaleY = if (flipVertical) -1f else 1f
            // createBitmap re-centres the result, so the pivot of the flip does not matter.
            if (flipHorizontal || flipVertical) postScale(scaleX, scaleY, width / 2f, height / 2f)
        }
    }
}
