package com.sza.fastmediasorter.ui.common.widget

/**
 * Decides how many columns the settings group grid uses for a content width (S5255).
 *
 * The grid's resource integer states the minimum the orientation asks for - 1 in portrait, 2 in
 * landscape (S1161) - and this policy grows the count with the window so a wide VR or desktop
 * window gets narrow group cards instead of two huge ones. Growth stops at [maxColumns], and the
 * count degrades one step at a time while a column would be narrower than [minColumnWidthPx],
 * instead of collapsing straight to one column the way a single all-or-nothing veto did.
 *
 * A pure function of widths, so the measure pass stays free of branching logic a test cannot
 * reach, the same shape as [SettingsValueStackPolicy].
 */
internal object SettingsGroupColumnPolicy {

    /**
     * @param contentWidthPx the grid's own content width, padding already subtracted.
     * @param minColumnWidthPx the narrowest column that can hold a settings card's rows.
     * @param requested the orientation's requested count; 1 keeps the portrait single column.
     * @param maxColumns the ceiling the count never exceeds, whatever the window width.
     */
    fun resolveColumns(contentWidthPx: Int, minColumnWidthPx: Int, requested: Int, maxColumns: Int): Int {
        if (requested <= 1 || contentWidthPx <= 0) return 1
        // The minimum comes from a dimension resource; a zero value would turn the growth division
        // into an ArithmeticException inside onMeasure, so the floor is structural, not cosmetic.
        val minColumnWidth = minColumnWidthPx.coerceAtLeast(1)
        val grown = maxOf(requested, contentWidthPx / minColumnWidth)
        var columns = grown.coerceAtMost(maxOf(maxColumns, 1))
        while (columns > 1 && contentWidthPx / columns < minColumnWidth) {
            columns--
        }
        return columns
    }
}
