package com.sza.fastmediasorter.ui.main.helpers

import android.content.Context
import android.util.AttributeSet
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.children

/**
 * ConstraintLayout host for a MainActivity resource list row.
 *
 * Runs [ResourceRowPathPlacementManager.updateForWidth] during [onMeasure] once the row width is
 * known, so RecyclerView layout, scroll recycling, and live metadata updates never miss or delay a
 * reflow pass.
 */
class ResourceRowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ConstraintLayout(context, attrs, defStyleAttr) {

    internal var placementManager: ResourceRowPathPlacementManager? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val changed = placementManager?.updateForWidth(MeasureSpec.getSize(widthMeasureSpec)) == true
            if (changed) invalidateConstraints()
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /**
     * The placement manager edits LayoutParams in place during measure, so the start/end constraints
     * must be re-resolved here, and ConstraintLayout re-reads them only for a layout-requested child.
     * A plain requestLayout() is not used: it would propagate to the RecyclerView mid-measure.
     */
    private fun invalidateConstraints() {
        children.forEach { child ->
            child.layoutParams.resolveLayoutDirection(child.layoutDirection)
            child.forceLayout()
        }
        forceLayout()
    }
}
