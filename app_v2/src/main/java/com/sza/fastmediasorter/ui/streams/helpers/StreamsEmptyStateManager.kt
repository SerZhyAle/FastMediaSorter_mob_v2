package com.sza.fastmediasorter.ui.streams.helpers

import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.streams.StreamsViewModel.MediaKindFilter
import com.sza.fastmediasorter.ui.streams.StreamsViewModel.StreamsUiState

/**
 * S0673/S5357: the visibility, wording and secondary action of the streams empty state.
 *
 * An empty catalog offers the channel list import. A list emptied by the search or a filter says so and
 * offers the way back, because "no streams yet" is false while the user's channels are merely hidden.
 * The secondary button is reused for both, so the D-pad chain of the empty state never changes.
 */
class StreamsEmptyStateManager(
    private val container: View,
    private val message: TextView,
    private val secondaryButton: MaterialButton,
    private val onImportChannelList: () -> Unit,
    private val onShowAll: () -> Unit,
) {
    private var filteredOut = false

    fun bind() {
        secondaryButton.setOnClickListener { if (filteredOut) onShowAll() else onImportChannelList() }
    }

    fun render(state: StreamsUiState) {
        container.isVisible = state.isEmpty
        filteredOut = state.isFilteredEmpty
        val context = message.context
        val kindLabel = when (state.filter.mediaKind) {
            MediaKindFilter.ALL -> null
            MediaKindFilter.AUDIO -> R.string.streams_filter_media_audio
            MediaKindFilter.VIDEO -> R.string.streams_filter_media_video
            MediaKindFilter.OWN -> R.string.streams_filter_media_own
            MediaKindFilter.RECENT -> R.string.streams_filter_media_recent
        }
        message.text = when {
            !filteredOut -> context.getString(R.string.streams_empty)
            kindLabel == null -> context.getString(R.string.streams_empty_filtered)
            else -> context.getString(R.string.streams_empty_filtered_kind, context.getString(kindLabel))
        }
        secondaryButton.setText(
            if (filteredOut) R.string.streams_media_filter_clear else R.string.streams_import_catalog,
        )
    }
}
