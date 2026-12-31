package com.sza.fastmediasorter.ui.streams.helpers

import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.streams.StreamsViewModel
import com.sza.fastmediasorter.util.showBoundToHost

/** Sort-mode picker of the Streams screen, mapping each label to a [StreamsViewModel.SortMode]. */
internal object StreamsSortDialogManager {

    fun show(
        activity: AppCompatActivity,
        current: StreamsViewModel.SortMode,
        onSort: (StreamsViewModel.SortMode) -> Unit,
    ) {
        val modes = StreamsViewModel.SortMode.entries.toTypedArray()
        val labels = modes.map { activity.getString(sortLabel(it)) }.toTypedArray()
        val checked = modes.indexOf(current).coerceAtLeast(0)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.streams_sort)
            .setSingleChoiceItems(labels, checked) { d, which ->
                onSort(modes[which])
                d.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        // Single-choice list dismisses itself on pick; Escape-dismiss is the only added contract.
        DialogKeyboardDelegate.applyTo(dialog) {}
        dialog.showBoundToHost(activity)
    }

    private fun sortLabel(mode: StreamsViewModel.SortMode): Int = when (mode) {
        StreamsViewModel.SortMode.NAME -> R.string.streams_sort_name
        StreamsViewModel.SortMode.TOPIC -> R.string.streams_sort_topic
        StreamsViewModel.SortMode.LANGUAGE -> R.string.streams_sort_language
        StreamsViewModel.SortMode.COUNTRY -> R.string.streams_sort_country
        StreamsViewModel.SortMode.RECENT -> R.string.streams_sort_recent
    }
}
