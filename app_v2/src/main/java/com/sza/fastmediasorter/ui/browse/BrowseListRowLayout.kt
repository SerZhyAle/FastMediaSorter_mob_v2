package com.sza.fastmediasorter.ui.browse

import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.isGone
import androidx.core.view.marginEnd
import androidx.core.view.marginStart
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemMediaFileBinding
import com.sza.fastmediasorter.ui.common.RowTouchTarget

/**
 * Root of a file browser list row. The action buttons stay beside the file name while the name still gets a
 * readable width, and move to a second line otherwise: their chain is anchored to the end edge, so on a narrow
 * row it would be drawn over the thumbnail and its checkbox.
 *
 * Decided during measure, because only there the row width is known and still current after a rotation.
 */
class BrowseListRowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ConstraintLayout(context, attrs, defStyleAttr) {

    private lateinit var thumbnail: View
    private lateinit var fileName: View
    private lateinit var checkbox: View
    private lateinit var actions: List<View>

    /** The constraints as inflated, which differ between the flavor variants of this row. */
    private var inlineEdges: List<Pair<View, Edges>> = emptyList()
    private var isWrapped = false
    private var isCentered = false

    /** A folder row has no second-line content of its own: name, count and buttons center on the row. */
    var centerActions = false
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onFinishInflate() {
        super.onFinishInflate()
        val row = ItemMediaFileBinding.bind(this)
        // Only the noLegal row frames its thumbnail, so the frame is not a field of the standard binding.
        thumbnail = findViewById<View>(R.id.flThumbnailFrame) ?: row.ivThumbnail
        fileName = row.tvFileName
        checkbox = row.cbSelect
        actions = listOf(
            row.btnFavorite,
            row.btnOverflowMenu,
            row.btnCopyItem,
            row.btnMoveItem,
            row.btnRenameItem,
            row.btnDeleteItem,
            row.btnPlayInline
        )
        val moved = actions + listOf(thumbnail, fileName, row.tvFileInfo, row.ivDragHandle)
        inlineEdges = moved.map { it to Edges.of(it.layoutParams as LayoutParams) }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            updatePlacement(needsSecondLine(MeasureSpec.getSize(widthMeasureSpec)))
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun needsSecondLine(rowWidth: Int): Boolean {
        // Button sizes are fixed pixel values, so they are known before the children are measured.
        val actionsWidth = actions.filterNot { it.isGone }.sumOf { it.layoutParams.width }
        val textWidth = rowWidth - paddingStart - paddingEnd - leadingWidth() - actionsWidth -
            fileName.marginStart - fileName.marginEnd
        val minTextWidth = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            MIN_TEXT_WIDTH_SP,
            resources.displayMetrics
        )
        return actionsWidth > 0 && textWidth < minTextWidth
    }

    private fun leadingWidth(): Int {
        if (thumbnail.isGone) return 0
        val checkboxBesideThumbnail = (checkbox.layoutParams as LayoutParams).topToTop == thumbnail.id
        val checkboxWidth = if (checkboxBesideThumbnail) {
            RowTouchTarget.dpToPx(resources, CHECKBOX_SLOT_DP)
        } else {
            0
        }
        return checkboxWidth + thumbnail.layoutParams.width + thumbnail.marginStart
    }

    private fun updatePlacement(wrap: Boolean) {
        var changed = alignRowCheckbox(wrap)
        val center = centerActions && !wrap
        if (wrap != isWrapped || center != isCentered) {
            isWrapped = wrap
            isCentered = center
            inlineEdges.forEach { (view, inline) ->
                val params = view.layoutParams as LayoutParams
                val target = when {
                    wrap -> wrappedEdges(view, inline)
                    center -> centeredEdges(view, inline)
                    else -> inline
                }
                target.writeTo(params)
                if (view === fileName) {
                    params.verticalChainStyle =
                        if (center) LayoutParams.CHAIN_PACKED else LayoutParams.CHAIN_SPREAD
                }
                view.layoutParams = params
            }
            changed = true
        }
        // A child's own layout request stops at a parent that is already awaiting layout, and ConstraintLayout
        // rebuilds its solver only once it is marked dirty itself.
        if (changed) forceLayout()
    }

    private fun centeredEdges(view: View, inline: Edges): Edges = when {
        view in actions -> inline.copy(topToTop = LayoutParams.PARENT_ID, topToBottom = LayoutParams.UNSET)
        // The buttons now reach the name's line, so the name ends where they begin.
        view === fileName -> inline.copy(endToStart = R.id.barrierActions, endToEnd = LayoutParams.UNSET)
        else -> inline
    }

    private fun wrappedEdges(view: View, inline: Edges): Edges = when {
        view in actions -> inline.copy(topToTop = LayoutParams.UNSET, topToBottom = R.id.barrierRowContent)
        view === thumbnail -> inline.copy(bottomToBottom = LayoutParams.UNSET)
        view.id == R.id.ivDragHandle -> inline.copy(bottomToBottom = R.id.barrierRowContent)
        // Both text lines run to the end edge: the buttons their barrier follows are now below them.
        view === fileName -> inline.copy(
            bottomToTop = LayoutParams.UNSET,
            endToStart = R.id.ivDragHandle,
            endToEnd = LayoutParams.UNSET
        )
        else -> inline.copy(
            bottomToBottom = LayoutParams.UNSET,
            endToStart = R.id.ivDragHandle,
            endToEnd = LayoutParams.UNSET
        )
    }

    /**
     * A checkbox centered on the whole row (audio-only mode, no thumbnail) would sit on the second line's buttons.
     * Checked on every measure because each bind writes the checkbox constraints again.
     */
    private fun alignRowCheckbox(wrap: Boolean): Boolean {
        val params = checkbox.layoutParams as LayoutParams
        val bottom = if (wrap) LayoutParams.UNSET else LayoutParams.PARENT_ID
        val stale = params.topToTop == LayoutParams.PARENT_ID && params.bottomToBottom != bottom
        if (stale) {
            params.bottomToBottom = bottom
            checkbox.layoutParams = params
        }
        return stale
    }

    private data class Edges(
        val topToTop: Int,
        val topToBottom: Int,
        val bottomToTop: Int,
        val bottomToBottom: Int,
        val endToStart: Int,
        val endToEnd: Int
    ) {
        fun writeTo(params: LayoutParams) {
            params.topToTop = topToTop
            params.topToBottom = topToBottom
            params.bottomToTop = bottomToTop
            params.bottomToBottom = bottomToBottom
            params.endToStart = endToStart
            params.endToEnd = endToEnd
        }

        companion object {
            fun of(params: LayoutParams) = Edges(
                topToTop = params.topToTop,
                topToBottom = params.topToBottom,
                bottomToTop = params.bottomToTop,
                bottomToBottom = params.bottomToBottom,
                endToStart = params.endToStart,
                endToEnd = params.endToEnd
            )
        }
    }

    private companion object {
        const val MIN_TEXT_WIDTH_SP = 80f
        const val CHECKBOX_SLOT_DP = 28
    }
}
