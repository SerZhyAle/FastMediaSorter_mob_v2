package com.sza.fastmediasorter.ui.main.helpers

import android.view.View
import android.widget.TextView
import androidx.constraintlayout.widget.Barrier
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.doOnPreDraw
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.utils.widestUnbreakableRunPx

/**
 * Places a resource row's address beside the source chip or below the chip line (S5070).
 *
 * The chip and the media-type marker never shrink, so on a narrow screen with a long locale or a large font the
 * column beside them can fall under one word of the address, which then breaks mid-word. The address stays beside
 * the chip while that column holds its widest unbreakable run, so a row that fits keeps its height; otherwise it
 * moves under the chip line and runs up to the side actions. The column is measured from the widgets of
 * [chipColumnBarrier], none of which depends on where the address sits, so a switch never flips the next verdict.
 */
internal class ResourceRowPathPlacementManager(
    private val rowLayout: ConstraintLayout,
    private val pathView: TextView,
    private val iconView: View,
    private val chipColumnBarrier: Barrier,
) : View.OnLayoutChangeListener {

    private var placedBelow = false

    fun attach() {
        rowLayout.removeOnLayoutChangeListener(this)
        rowLayout.addOnLayoutChangeListener(this)
    }

    override fun onLayoutChange(
        view: View,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        oldLeft: Int,
        oldTop: Int,
        oldRight: Int,
        oldBottom: Int,
    ) {
        // A constraint change made inside a RecyclerView layout pass loses its re-measure; pre-draw keeps it.
        rowLayout.doOnPreDraw { applyPlacement() }
    }

    private fun applyPlacement() {
        val below = pathView.visibility == View.VISIBLE && !fitsBesideChip()
        if (below == placedBelow) return
        placedBelow = below
        val params = pathView.layoutParams as ConstraintLayout.LayoutParams
        params.topToBottom = if (below) R.id.barrierChipLineBottom else R.id.tvResourceName
        params.endToStart = if (below) R.id.barrierSideActionsStart else R.id.barrierRight
        pathView.layoutParams = params
    }

    private fun fitsBesideChip(): Boolean {
        val cluster = chipColumnBarrier.referencedIds.toList()
            .mapNotNull { id: Int -> rowLayout.findViewById<View?>(id) }
            .filter { view: View -> view.visibility != View.GONE }
        val gap = if (rowLayout.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            iconView.left - (cluster.maxOfOrNull { it.right } ?: rowLayout.paddingLeft)
        } else {
            (cluster.minOfOrNull { it.left } ?: (rowLayout.width - rowLayout.paddingRight)) - iconView.right
        }
        val params = pathView.layoutParams as ConstraintLayout.LayoutParams
        val column = gap - params.marginStart - params.marginEnd -
            pathView.totalPaddingLeft - pathView.totalPaddingRight
        return pathView.widestUnbreakableRunPx(pathView.text) <= column
    }
}
