package com.sza.fastmediasorter.ui.streams.helpers

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.os.ConfigurationCompat
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.streams.StreamsViewModel.MediaKindFilter
import com.sza.fastmediasorter.ui.streams.StreamsViewModel.StreamsUiState
import java.util.Locale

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
        message.text = if (filteredOut) {
            filteredMessage(context, state)
        } else {
            context.getString(R.string.streams_empty)
        }
        secondaryButton.setText(
            if (filteredOut) R.string.streams_media_filter_clear else R.string.streams_import_catalog,
        )
    }

    companion object {
        /** The text of a list emptied by the search query or a filter: it names everything that is at work. */
        internal fun filteredMessage(context: Context, state: StreamsUiState): String {
            val filter = state.filter
            val query = filter.query.trim()
            val kind = kindLabel(filter.mediaKind)?.let(context::getString)
            val facets = facetLabels(context, state)
            if (query.isEmpty() && facets.isEmpty()) {
                return if (kind == null) {
                    context.getString(R.string.streams_empty_filtered)
                } else {
                    context.getString(R.string.streams_empty_filtered_kind, kind)
                }
            }
            val active = (listOfNotNull(kind) + facets).joinToString()
            return when {
                active.isEmpty() -> context.getString(R.string.streams_empty_filtered_query, query)
                query.isEmpty() -> context.getString(R.string.streams_empty_filtered_facets, active)
                else -> context.getString(R.string.streams_empty_filtered_query_facets, query, active)
            }
        }

        @StringRes
        private fun kindLabel(kind: MediaKindFilter): Int? = when (kind) {
            MediaKindFilter.ALL -> null
            MediaKindFilter.AUDIO -> R.string.streams_filter_media_audio
            MediaKindFilter.VIDEO -> R.string.streams_filter_media_video
            MediaKindFilter.OWN -> R.string.streams_filter_media_own
            MediaKindFilter.RECENT -> R.string.streams_filter_media_recent
        }

        /** Every set facet except the media kind, labelled the way the filter dialog labels it. */
        private fun facetLabels(context: Context, state: StreamsUiState): List<String> {
            val filter = state.filter
            return listOfNotNull(
                filter.collectionId?.let { collectionLabel(context, state, it) },
                StreamCategoryOptionMapper.label(context, filter.category),
                StreamTopicRubricCatalog.label(context, filter.topic),
                filter.language?.let { language ->
                    StreamLanguageOptionMapper.languageOptions(context, listOf(language))
                        .firstOrNull()?.label ?: language
                },
                filter.country?.let { country ->
                    StreamCountryOptionMapper.countryOptions(context, listOf(country))
                        .firstOrNull()?.label ?: country
                },
                filter.domain,
                context.getString(R.string.streams_filter_pinned_only).takeIf { filter.pinnedOnly },
            )
        }

        private fun collectionLabel(context: Context, state: StreamsUiState, collectionId: String): String {
            val locale = ConfigurationCompat.getLocales(context.resources.configuration).get(0)
                ?: Locale.getDefault()
            val name = state.collections.firstOrNull { it.id == collectionId }
                ?.let { StreamCollectionNameResolver.resolve(it.id, it.namesJson, locale) }
            return name ?: context.getString(R.string.streams_filter_collection)
        }
    }
}
