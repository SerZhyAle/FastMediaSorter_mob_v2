package com.sza.fastmediasorter.domain.model

import com.sza.fastmediasorter.domain.usecase.AdjustImageUseCase
import com.sza.fastmediasorter.domain.usecase.ApplyImageFilterUseCase
import com.sza.fastmediasorter.domain.usecase.FlipImageUseCase

/**
 * Edits chosen in the image edit dialog but not yet written: the preview draws it and Apply writes it
 * in one pass. Geometry is applied before colour, rotation before the flips.
 */
data class ImageEditPlan(
    val rotationDegrees: Int = 0,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
    val filter: ApplyImageFilterUseCase.FilterType? = null,
    val adjustments: AdjustImageUseCase.Adjustments = AdjustImageUseCase.Adjustments(),
) {
    val isIdentity: Boolean
        get() = rotationDegrees == 0 && !flipHorizontal && !flipVertical && filter == null &&
            adjustments == AdjustImageUseCase.Adjustments()

    /** Adds a clockwise turn; the result is always one of 0, 90, 180, 270. */
    fun rotatedBy(degrees: Int): ImageEditPlan =
        copy(rotationDegrees = Math.floorMod(rotationDegrees + degrees, FULL_TURN))

    fun toggledFlip(direction: FlipImageUseCase.FlipDirection): ImageEditPlan = when (direction) {
        FlipImageUseCase.FlipDirection.HORIZONTAL -> copy(flipHorizontal = !flipHorizontal)
        FlipImageUseCase.FlipDirection.VERTICAL -> copy(flipVertical = !flipVertical)
    }

    /** Choosing the active filter again clears it, so a filter can be taken back without Reset. */
    fun withFilter(type: ApplyImageFilterUseCase.FilterType): ImageEditPlan =
        copy(filter = if (filter == type) null else type)

    private companion object {
        const val FULL_TURN = 360
    }
}
