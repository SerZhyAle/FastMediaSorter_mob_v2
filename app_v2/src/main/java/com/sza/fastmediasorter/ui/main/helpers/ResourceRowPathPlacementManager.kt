package com.sza.fastmediasorter.ui.main.helpers

import android.view.View
import android.widget.TextView
import androidx.constraintlayout.widget.Barrier
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.doOnPreDraw
import androidx.core.view.updateLayoutParams
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.utils.widestUnbreakableRunPx

/**
 * Places a resource row's metadata column beside or below the name (S5412), and its address beside or below that
 * column (S5070).
 *
 * The counter, the media-type marker and the status widgets never shrink, so on a narrow screen with a long locale
 * or a large font the width beside them can fall under one word, which then breaks mid-word or letter by letter.
 * The column stays beside the name while that width holds the name's longest word, and the address stays beside the
 * column while that width holds the address, so a row that fits keeps its height. Otherwise the column moves under
 * the name, or the address under the column, and the freed line runs up to the side actions. Both verdicts read only
 * horizontal positions of the [metaColumnBarrier] widgets, which neither move changes, so a switch never flips the
 * next verdict.
 */
internal class ResourceRowPathPlacementManager(
    private val rowLayout: ConstraintLayout,
    private val pathView: TextView,
    private val iconView: View,
    private val metaColumnBarrier: Barrier,
) : View.OnLayoutChangeListener {

    private var metaBelowName = false
    private var pathBelowMeta = false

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
        rowLayout.doOnPreDraw {
            placeMetaColumn()
            placePath()
        }
    }

    private fun placeMetaColumn() {
        val nameView = rowLayout.findViewById<TextView>(R.id.tvResourceName)
        val below = nameView.widestUnbreakableRunPx(nameView.text) > widthBesideMeta(nameView)
        if (below == metaBelowName) return
        metaBelowName = below
        val belowName = if (below) R.id.tvResourceName else ConstraintLayout.LayoutParams.UNSET
        val besideName = if (below) ConstraintLayout.LayoutParams.UNSET else R.id.tvResourceName
        nameView.updateLayoutParams<ConstraintLayout.LayoutParams> {
            endToStart = if (below) R.id.barrierSideActionsStart else R.id.barrierNameEnd
        }
        rowLayout.findViewById<View>(R.id.tvFileCount).updateLayoutParams<ConstraintLayout.LayoutParams> {
            baselineToBaseline = besideName
            topToBottom = belowName
        }
        // The media-type marker is not listed: it hangs under the counter and follows it.
        STATUS_WIDGET_IDS.forEach { id ->
            rowLayout.findViewById<View>(id).updateLayoutParams<ConstraintLayout.LayoutParams> {
                topToTop = besideName
                topToBottom = belowName
            }
        }
    }

    private fun placePath() {
        val below = pathView.visibility == View.VISIBLE &&
            pathView.paint.measureText(pathView.text?.toString().orEmpty()) > widthBesideMeta(pathView)
        if (below == pathBelowMeta) return
        pathBelowMeta = below
        pathView.updateLayoutParams<ConstraintLayout.LayoutParams> {
            topToBottom = if (below) R.id.barrierMetaBottom else R.id.tvResourceName
            endToStart = if (below) R.id.barrierSideActionsStart else R.id.barrierRight
        }
    }

    /** Text width [textView] gets on a line it shares with the metadata column and the side actions. */
    private fun widthBesideMeta(textView: TextView): Int {
        val cluster = metaColumnBarrier.referencedIds.toList()
            .mapNotNull { id: Int -> rowLayout.findViewById<View?>(id) }
            .filter { view: View -> view.visibility != View.GONE }
        val gap = if (rowLayout.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            iconView.left - (cluster.maxOfOrNull { it.right } ?: rowLayout.paddingLeft)
        } else {
            (cluster.minOfOrNull { it.left } ?: (rowLayout.width - rowLayout.paddingRight)) - iconView.right
        }
        val params = textView.layoutParams as ConstraintLayout.LayoutParams
        return gap - params.marginStart - params.marginEnd - textView.totalPaddingLeft - textView.totalPaddingRight
    }

    private companion object {
        val STATUS_WIDGET_IDS = listOf(
            R.id.tvDestinationBadge,
            R.id.tvDestinationMark,
            R.id.ivPinProtected,
            R.id.tvWritableIndicator,
            R.id.tvAvailabilityIndicator,
        )
    }
}
