package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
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
import javax.inject.Inject

/**
 * UseCase for applying color filters to images: grayscale, sepia, negative
 * Uses Android ColorMatrix for efficient color transformations
 */
class ApplyImageFilterUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    // S0473/S0482: usage-statistics sink. Fire-and-forget; no-ops when collection is disabled.
    private val statsSink: StatsSink,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    enum class FilterType {
        GRAYSCALE,
        SEPIA,
        NEGATIVE
    }

    /**
     * @param recordStats S0482: record one IMAGE_EDIT metric on success. Disabled by
     *   NetworkImageEditUseCase, which counts once after the upload lands to avoid double-counting.
     * @param outputPath where to write the result; null replaces [imagePath].
     */
    suspend fun execute(
        imagePath: String,
        filterType: FilterType,
        recordStats: Boolean = true,
        outputPath: String? = null,
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            // Applying filter

            val file = File(imagePath)
            ImageFileEditor.edit(file, outputPath?.let(::File) ?: file, "filter") { upright ->
                ImageEditColorMatrices.draw(upright, ImageEditColorMatrices.forFilter(filterType))
            }

            // Filter applied successfully
            MediaStoreNotifier.notifyFile(context, outputPath ?: imagePath, "modification")
            if (recordStats) statsSink.record(StatsEvent.Edit(EditKind.IMAGE_EDIT))
            Result.success(Unit)
        } catch (e: OutOfMemoryError) {
            // An Error, not an Exception: without this arm a large photo crashes the caller.
            Timber.e(e, "Failed to apply filter: $filterType")
            Result.failure(e)
        } catch (e: Exception) {
            Timber.e(e, "Failed to apply filter: $filterType")
            Result.failure(e)
        }
    }
}
