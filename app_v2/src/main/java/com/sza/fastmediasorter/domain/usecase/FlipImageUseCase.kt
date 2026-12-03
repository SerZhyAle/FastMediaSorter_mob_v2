package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import com.sza.fastmediasorter.domain.stats.EditKind
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.util.image.ImageFileEditor
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/**
 * Use case for flipping images horizontally or vertically
 * Keeps the metadata; the pixels are saved upright (see ImageFileEditor)
 */
class FlipImageUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    // S0473/S0482: usage-statistics sink. Fire-and-forget; no-ops when collection is disabled.
    private val statsSink: StatsSink,
) {

    enum class FlipDirection {
        HORIZONTAL,
        VERTICAL
    }

    /**
     * Flip image in specified direction
     * @param imagePath absolute path to image file
     * @param direction flip direction (HORIZONTAL or VERTICAL)
     * @param recordStats S0482: record one IMAGE_EDIT metric on success. Disabled by
     *   NetworkImageEditUseCase, which counts once after the upload lands to avoid double-counting.
     * @param outputPath where to write the result; null replaces [imagePath].
     * @return Result with success/failure
     */
    suspend fun execute(
        imagePath: String,
        direction: FlipDirection,
        recordStats: Boolean = true,
        outputPath: String? = null,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val file = File(imagePath)
                ImageFileEditor.edit(file, outputPath?.let(::File) ?: file, "flip") { upright ->
                    val matrix = flipMatrix(upright, direction)
                    Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, matrix, true)
                }
                Timber.d("Successfully flipped image $direction: $imagePath")
                MediaStoreNotifier.notifyFile(context, outputPath ?: imagePath, "modification")
                if (recordStats) statsSink.record(StatsEvent.Edit(EditKind.IMAGE_EDIT))
                Result.success(Unit)
            } catch (e: OutOfMemoryError) {
                // An Error, not an Exception: without this arm a large photo crashes the caller.
                Timber.e(e, "Out of memory flipping image: $imagePath")
                Result.failure(e)
            } catch (e: Exception) {
                Timber.e(e, "Failed to flip image: $imagePath")
                Result.failure(e)
            }
        }

    private fun flipMatrix(bitmap: Bitmap, direction: FlipDirection): Matrix = Matrix().apply {
        val centerX = bitmap.width / 2f
        val centerY = bitmap.height / 2f
        when (direction) {
            FlipDirection.HORIZONTAL -> postScale(-1f, 1f, centerX, centerY)
            FlipDirection.VERTICAL -> postScale(1f, -1f, centerX, centerY)
        }
    }
}
