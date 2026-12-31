package com.sza.fastmediasorter.ui.common.widget

import android.os.Bundle
import android.os.Parcelable
import androidx.core.os.BundleCompat

/**
 * Saved state of a reusable row, stored under the row's own id.
 *
 * Every instance of a row inflates the same layout, so the controls inside share their ids. The
 * framework saves view state per id, so without this all rows of a screen came back after a rotation
 * with the value of the last one, and the listeners wrote that value to the settings. A row therefore
 * freezes and thaws only itself and carries the value of its control here.
 */
internal object RowSavedState {
    private const val KEY_SUPER = "rowSuperState"

    fun wrap(superState: Parcelable?, putValue: Bundle.() -> Unit): Parcelable =
        Bundle().apply {
            putParcelable(KEY_SUPER, superState)
            putValue()
        }

    fun superStateOf(state: Parcelable?): Parcelable? =
        if (state is Bundle) {
            BundleCompat.getParcelable(state, KEY_SUPER, Parcelable::class.java)
        } else {
            state
        }
}
