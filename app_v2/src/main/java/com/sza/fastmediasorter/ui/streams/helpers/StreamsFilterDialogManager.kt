package com.sza.fastmediasorter.ui.streams.helpers

import android.view.View
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.os.ConfigurationCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogStreamsFilterBinding
import com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamCollectionsUseCase
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.dialog.SearchableOptionPickerDialog
import com.sza.fastmediasorter.ui.streams.StreamsViewModel
import java.util.Locale

/**
 * Hosts the streams filter dialog so [com.sza.fastmediasorter.ui.streams.StreamsActivity] stays free of
 * dialog logic (Rule 3/5). Presents the All/Audio/Video/Own/Recent media-kind toggle on top, then the
 * curated collection row (S2669), then category and language as two tappable columns, then full-width
 * topic (S1168), then country (S0761) and domain (TLD, e.g. `.ua`) as two tappable columns; each opens a
 * [SearchableOptionPickerDialog]. "Clear filters" is a button in the dialog body and resets in place without
 * dismissing; the button bar holds Cancel and OK. Selections are applied live through [onApply] (the ViewModel
 * owns the actual filtering), so closing without OK re-applies the selection the dialog was opened with.
 *
 * Each of the six pickers reports back under its own FragmentResult key, so one FragmentManager can
 * carry all six without a pick reaching the wrong filter.
 */
class StreamsFilterDialogManager(
    private val activity: FragmentActivity,
) {

    /** Snapshot of every facet controlled by the streams filter dialog. */
    data class FilterSelection(
        val collectionId: String?,
        val category: String?,
        val topic: String?,
        val language: String?,
        val country: String?,
        val domain: String?,
        val mediaKind: StreamsViewModel.MediaKindFilter,
        val pinnedOnly: Boolean,
    )

    fun show(
        state: StreamsViewModel.StreamsUiState,
        onApply: (FilterSelection) -> Unit,
    ) {
        val binding = DialogStreamsFilterBinding.inflate(activity.layoutInflater)
        var selection = FilterSelection(
            collectionId = state.filter.collectionId,
            category = state.filter.category,
            topic = state.filter.topic,
            language = state.filter.language,
            country = state.filter.country,
            domain = state.filter.domain,
            mediaKind = state.filter.mediaKind,
            pinnedOnly = state.filter.pinnedOnly,
        )

        fun applySelection(next: FilterSelection) {
            selection = next
            renderValues(binding, state, selection)
            onApply(selection)
        }

        renderValues(binding, state, selection)
        // A catalog without collections has nothing to pick, so the row is hidden rather than dead.
        binding.rowCollection.isVisible = state.collections.isNotEmpty()
        // A catalog without topics would open an empty picker, so the row is hidden rather than dead.
        binding.rowTopic.isVisible = state.facets.topics.isNotEmpty()
        renderFacetAvailability(binding, state.facets)
        binding.toggleMediaKind.check(mediaKindButtonId(binding, selection.mediaKind))
        binding.checkPinnedOnly.isChecked = selection.pinnedOnly

        registerPickerListeners { update -> applySelection(update(selection)) }
        bindPickerRows(binding, state) { selection }

        binding.toggleMediaKind.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            applySelection(selection.copy(mediaKind = mediaKindOf(binding, checkedId)))
        }

        binding.checkPinnedOnly.setOnCheckedChangeListener { _, isChecked ->
            applySelection(selection.copy(pinnedOnly = isChecked))
        }

        binding.btnClearFilters.setOnClickListener {
            val cleared = FilterSelection(
                collectionId = null,
                category = null,
                topic = null,
                language = null,
                country = null,
                domain = null,
                mediaKind = StreamsViewModel.MediaKindFilter.ALL,
                pinnedOnly = false,
            )
            binding.toggleMediaKind.check(binding.btnMediaAll.id)
            binding.checkPinnedOnly.isChecked = false
            applySelection(cleared)
        }

        val initial = selection
        buildDialog(binding) { if (selection != initial) onApply(initial) }.show()
    }

    private fun renderValues(
        binding: DialogStreamsFilterBinding,
        state: StreamsViewModel.StreamsUiState,
        selection: FilterSelection,
    ) {
        binding.tvCollectionValue.text = collectionLabel(state.collections, selection.collectionId)
        binding.tvCategoryValue.text = StreamCategoryOptionMapper.label(activity, selection.category)
            ?: activity.getString(R.string.streams_filter_all)
        // S1477: the picked rubric is shown localized; `topic` itself stays the catalog id.
        binding.tvTopicValue.text = StreamTopicRubricCatalog.label(activity, selection.topic)
            ?: activity.getString(R.string.streams_filter_all)
        binding.tvLanguageValue.text = languageLabel(selection.language)
        binding.tvCountryValue.text = countryLabel(selection.country)
        binding.tvDomainValue.text = selection.domain ?: activity.getString(R.string.streams_filter_all)
    }

    // Registered per show() because a pick lands in these locals: this parent is a plain AlertDialog,
    // not a DialogFragment, so it dies with the Activity. The FragmentManager holds the pending
    // result, so a pick made after recreation applies the next time the filter dialog is opened.
    // A null id is the picker's leading "All" reset row and reads as "filter cleared".
    private fun registerPickerListeners(onUpdate: ((FilterSelection) -> FilterSelection) -> Unit) {
        val fragmentManager = activity.supportFragmentManager
        fragmentManager.setFragmentResultListener(KEY_COLLECTION, activity) { _, bundle ->
            val picked = bundle.getString(SearchableOptionPickerDialog.RESULT_OPTION_ID)
            onUpdate { it.copy(collectionId = picked) }
        }
        fragmentManager.setFragmentResultListener(KEY_CATEGORY, activity) { _, bundle ->
            val picked = bundle.getString(SearchableOptionPickerDialog.RESULT_OPTION_ID)
            onUpdate { it.copy(category = picked) }
        }
        fragmentManager.setFragmentResultListener(KEY_TOPIC, activity) { _, bundle ->
            val picked = bundle.getString(SearchableOptionPickerDialog.RESULT_OPTION_ID)
            onUpdate { it.copy(topic = picked) }
        }
        fragmentManager.setFragmentResultListener(KEY_LANGUAGE, activity) { _, bundle ->
            val picked = bundle.getString(SearchableOptionPickerDialog.RESULT_OPTION_ID)
            onUpdate { it.copy(language = picked) }
        }
        fragmentManager.setFragmentResultListener(KEY_COUNTRY, activity) { _, bundle ->
            val picked = bundle.getString(SearchableOptionPickerDialog.RESULT_OPTION_ID)
            onUpdate { it.copy(country = picked) }
        }
        fragmentManager.setFragmentResultListener(KEY_DOMAIN, activity) { _, bundle ->
            val picked = bundle.getString(SearchableOptionPickerDialog.RESULT_OPTION_ID)
            onUpdate { it.copy(domain = picked) }
        }
    }

    private fun bindPickerRows(
        binding: DialogStreamsFilterBinding,
        state: StreamsViewModel.StreamsUiState,
        currentSelection: () -> FilterSelection,
    ) {
        binding.rowCollection.setOnClickListener {
            val options = collectionOptions(state.collections)
            openPicker(
                R.string.streams_filter_collection,
                options,
                currentSelection().collectionId,
                KEY_COLLECTION,
                TAG_COLLECTION,
            )
        }
        binding.rowCategory.setOnClickListener {
            val options = StreamCategoryOptionMapper.categoryOptions(activity, state.facets.categories)
            openPicker(
                R.string.streams_filter_category,
                options,
                currentSelection().category,
                KEY_CATEGORY,
                TAG_CATEGORY,
            )
        }
        binding.rowTopic.setOnClickListener {
            val options = StreamLanguageOptionMapper.rubricOptions(activity, state.facets.topics)
            openPicker(R.string.streams_filter_topic, options, currentSelection().topic, KEY_TOPIC, TAG_TOPIC)
        }
        binding.rowLanguage.setOnClickListener {
            val options = StreamLanguageOptionMapper.languageOptions(activity, state.facets.languages)
            openPicker(
                R.string.streams_filter_language,
                options,
                currentSelection().language,
                KEY_LANGUAGE,
                TAG_LANGUAGE,
            )
        }
        binding.rowCountry.setOnClickListener {
            val options = StreamCountryOptionMapper.countryOptions(activity, state.facets.countries)
            openPicker(
                R.string.streams_filter_country,
                options,
                currentSelection().country,
                KEY_COUNTRY,
                TAG_COUNTRY,
            )
        }
        binding.rowDomain.setOnClickListener {
            val options = domainOptions(state.facets.domains)
            openPicker(R.string.streams_filter_domain, options, currentSelection().domain, KEY_DOMAIN, TAG_DOMAIN)
        }
    }

    private fun domainOptions(domains: List<String>): List<SearchableOptionPickerDialog.Option> =
        domains.map { tld -> SearchableOptionPickerDialog.Option(id = tld, label = tld) }

    /**
     * Category/language and country/domain share two-column rows, so hiding one would leave its neighbour at
     * half width; a facet with nothing to pick dims and disables its row instead, because the picker closes
     * itself when it has no options and the tap would read as dead.
     */
    private fun renderFacetAvailability(
        binding: DialogStreamsFilterBinding,
        facets: StreamsViewModel.StreamsFacets,
    ) {
        setRowAvailable(binding.rowCategory, facets.categories.isNotEmpty())
        setRowAvailable(binding.rowLanguage, facets.languages.isNotEmpty())
        setRowAvailable(binding.rowCountry, facets.countries.isNotEmpty())
        setRowAvailable(binding.rowDomain, facets.domains.isNotEmpty())
    }

    private fun setRowAvailable(row: View, available: Boolean) {
        row.isEnabled = available
        row.alpha = if (available) 1f else DISABLED_ROW_ALPHA
    }

    private fun openPicker(
        @StringRes titleRes: Int,
        options: List<SearchableOptionPickerDialog.Option>,
        selectedId: String?,
        requestKey: String,
        tag: String,
    ) {
        SearchableOptionPickerDialog.newInstance(
            title = activity.getString(titleRes),
            options = options,
            selectedId = selectedId,
            requestKey = requestKey,
        ).show(activity.supportFragmentManager, tag)
    }

    /** Builds the filter dialog; [onDiscard] runs when it closes any other way than OK. */
    private fun buildDialog(
        binding: DialogStreamsFilterBinding,
        onDiscard: () -> Unit,
    ): AlertDialog {
        var accepted = false
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.streams_filter)
            .setView(binding.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ -> accepted = true }
            .create()
        dialog.setOnShowListener { DialogHelpEntryManager.installButton(dialog, "dialog_streams_filter") }
        // Dismiss, not cancel: Escape dismisses directly, and it must discard like Back and Cancel do.
        dialog.setOnDismissListener { if (!accepted) onDiscard() }
        // Escape discards; Enter confirms via OK (row/toggle changes already apply the filter live).
        DialogKeyboardDelegate.applyTo(dialog, onHelp = null, helpSurfaceId = "dialog_streams_filter") {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
        }
        return dialog
    }

    private fun mediaKindButtonId(
        binding: DialogStreamsFilterBinding,
        mediaKind: StreamsViewModel.MediaKindFilter,
    ): Int = when (mediaKind) {
        StreamsViewModel.MediaKindFilter.AUDIO -> binding.btnMediaAudio.id
        StreamsViewModel.MediaKindFilter.VIDEO -> binding.btnMediaVideo.id
        StreamsViewModel.MediaKindFilter.OWN -> binding.btnMediaOwn.id
        StreamsViewModel.MediaKindFilter.RECENT -> binding.btnMediaRecent.id
        StreamsViewModel.MediaKindFilter.ALL -> binding.btnMediaAll.id
    }

    private fun mediaKindOf(
        binding: DialogStreamsFilterBinding,
        checkedId: Int,
    ): StreamsViewModel.MediaKindFilter = when (checkedId) {
        binding.btnMediaAudio.id -> StreamsViewModel.MediaKindFilter.AUDIO
        binding.btnMediaVideo.id -> StreamsViewModel.MediaKindFilter.VIDEO
        binding.btnMediaOwn.id -> StreamsViewModel.MediaKindFilter.OWN
        binding.btnMediaRecent.id -> StreamsViewModel.MediaKindFilter.RECENT
        else -> StreamsViewModel.MediaKindFilter.ALL
    }

    /**
     * The leading "All" reset row is added by [SearchableOptionPickerDialog] itself, so the list carries
     * only the delivered collections, in the order the catalog gave them.
     */
    private fun collectionOptions(
        collections: List<ObserveStreamCollectionsUseCase.StreamCollection>,
    ): List<SearchableOptionPickerDialog.Option> {
        val locale = collectionLocale()
        return collections.map { collection ->
            SearchableOptionPickerDialog.Option(
                id = collection.id,
                label = StreamCollectionNameResolver.resolve(collection.id, collection.namesJson, locale),
            )
        }
    }

    /** The collection name the user reads, or "All" when no collection narrows the list. */
    private fun collectionLabel(
        collections: List<ObserveStreamCollectionsUseCase.StreamCollection>,
        collectionId: String?,
    ): String {
        val collection = collections.firstOrNull { it.id == collectionId }
            ?: return activity.getString(R.string.streams_filter_all)
        return StreamCollectionNameResolver.resolve(collection.id, collection.namesJson, collectionLocale())
    }

    private fun collectionLocale(): Locale =
        ConfigurationCompat.getLocales(activity.resources.configuration).get(0) ?: Locale.getDefault()

    /** Display-cases the active language id ("ukrainian" -> "Ukrainian"); "All" when no language is set. */
    private fun languageLabel(language: String?): String =
        if (language == null) {
            activity.getString(R.string.streams_filter_all)
        } else {
            StreamLanguageOptionMapper.languageOptions(activity, listOf(language)).firstOrNull()?.label ?: language
        }

    /** Decorates the active country code with its flag ("UA" -> "🇺🇦 UA"); "All" when no country is set. */
    private fun countryLabel(country: String?): String =
        if (country == null) {
            activity.getString(R.string.streams_filter_all)
        } else {
            StreamCountryOptionMapper.countryOptions(activity, listOf(country)).firstOrNull()?.label ?: country
        }

    private companion object {
        const val DISABLED_ROW_ALPHA = 0.38f

        const val KEY_COLLECTION = "streams_filter_collection_pick"
        const val KEY_CATEGORY = "streams_filter_category_pick"
        const val KEY_TOPIC = "streams_filter_topic_pick"
        const val KEY_LANGUAGE = "streams_filter_language_pick"
        const val KEY_COUNTRY = "streams_filter_country_pick"
        const val KEY_DOMAIN = "streams_filter_domain_pick"

        const val TAG_COLLECTION = "streams_collection_picker"
        const val TAG_CATEGORY = "streams_category_picker"
        const val TAG_TOPIC = "streams_topic_picker"
        const val TAG_LANGUAGE = "streams_language_picker"
        const val TAG_COUNTRY = "streams_country_picker"
        const val TAG_DOMAIN = "streams_domain_picker"
    }
}
